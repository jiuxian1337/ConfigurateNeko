package cc.configurateneko;

import cc.configurateneko.internal.CommentRenderer;
import cc.configurateneko.internal.ConfigValidator;
import cc.configurateneko.internal.ConfigWatcher;
import cc.configurateneko.serializer.DurationSerializer;
import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.SerializationException;
import org.spongepowered.configurate.yaml.NodeStyle;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Strongly-typed YAML configuration manager with schema migration, validation, localized comments,
 * atomic writes, change diffs, and hot reload.
 */
public final class ConfigManager<T> implements AutoCloseable {

    public record ReloadResult(boolean success, List<String> changes, List<String> errors, long elapsedMs) {}

    private static final String VERSION_KEY = "config-version";

    private final Class<T> type;
    private final Path file;
    private final int currentVersion;
    private final NavigableMap<Integer, MigrationStep> migrations;
    private final Function<T, String> language;
    private final Predicate<T> autoReload;
    private final String commentPrefix;
    private final Executor dispatcher;
    private final Logger logger;
    private final YamlConfigurationLoader loader;

    private volatile T config;
    private CommentedConfigurationNode lastNode;
    private ConfigWatcher watcher;

    private ConfigManager(Builder<T> builder) {
        this.type = builder.type;
        this.file = builder.file;
        this.currentVersion = builder.currentVersion;
        this.migrations = builder.migrations;
        this.language = builder.language;
        this.autoReload = builder.autoReload;
        this.commentPrefix = builder.commentPrefix;
        this.dispatcher = builder.dispatcher;
        this.logger = builder.logger;
        this.loader = yaml()
                .path(file)
                .defaultOptions(opts -> opts.serializers(s -> s.register(Duration.class, new DurationSerializer())))
                .build();
    }

    public static <T> Builder<T> builder(Class<T> type, Path file) {
        return new Builder<>(type, file);
    }

    public T getConfig() {
        return config;
    }

    public synchronized void init() {
        if (Files.exists(file)) {
            loadInitial();
        } else {
            config = newInstance();
            lastNode = save(config);
            logger.info("Generated default " + file.getFileName());
        }
        syncWatcher();
    }

    public synchronized ReloadResult reload() {
        long start = System.currentTimeMillis();
        if (!Files.exists(file)) {
            config = newInstance();
            lastNode = save(config);
            syncWatcher();
            return new ReloadResult(true, List.of("<created default>"), List.of(), System.currentTimeMillis() - start);
        }

        byte[] content = ConfigWatcher.read(file);
        List<String> errors = new ArrayList<>();
        try {
            CommentedConfigurationNode raw = loader.load();
            boolean migrated = migrate(raw);
            T candidate = deserialize(raw, null, errors);
            ConfigValidator.validate(candidate, "", null, errors);
            crossValidate(candidate, errors);
            if (!errors.isEmpty()) {
                remember(content);
                return new ReloadResult(false, List.of(), errors, System.currentTimeMillis() - start);
            }

            CommentedConfigurationNode next = buildNode(candidate);
            List<String> changes = new ArrayList<>();
            diff(lastNode, next, "", changes);
            boolean languageChanged = !Objects.equals(language.apply(config), language.apply(candidate));
            config = candidate;
            if (migrated || languageChanged) {
                lastNode = save(candidate);
            } else {
                lastNode = next;
                remember(content);
            }
            syncWatcher();
            return new ReloadResult(true, changes, List.of(), System.currentTimeMillis() - start);
        } catch (IOException e) {
            remember(content);
            return new ReloadResult(false, List.of(), List.of(e.getMessage()), System.currentTimeMillis() - start);
        }
    }

    @Override
    public synchronized void close() {
        if (watcher != null) {
            watcher.close();
            watcher = null;
        }
    }

    private void loadInitial() {
        try {
            CommentedConfigurationNode raw = loader.load();
            boolean migrated = migrate(raw);
            boolean incomplete = ConfigValidator.hasMissing(raw, type);
            T defaults = newInstance();
            List<String> repaired = new ArrayList<>();
            T loaded = deserialize(raw, defaults, repaired);
            ConfigValidator.validate(loaded, "", defaults, repaired);
            for (String error : repaired) {
                logger.warning("[Config] Repaired to default: " + error);
            }

            List<String> errors = new ArrayList<>();
            crossValidate(loaded, errors);
            if (!errors.isEmpty()) {
                logger.warning("[Config] Using defaults in memory: " + String.join("; ", errors));
                loaded = defaults;
            }

            config = loaded;
            lastNode = migrated || incomplete ? save(loaded) : buildNode(loaded);
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to read " + file.getFileName() + ", using defaults in memory", e);
            config = newInstance();
            lastNode = loader.createNode();
        }
    }

    /**
     * Deserializes {@code raw}. When {@code defaults} is given, each node failing type conversion is replaced
     * with its default value and reported in {@code repaired}; otherwise the first failure is thrown.
     */
    private T deserialize(CommentedConfigurationNode raw, T defaults, List<String> repaired) throws SerializationException {
        CommentedConfigurationNode defaultNode = defaults == null ? null : loader.createNode().set(type, defaults);
        Set<String> seen = new HashSet<>();
        while (true) {
            try {
                return raw.get(type, newInstance());
            } catch (SerializationException e) {
                if (defaultNode == null || e.path() == null || !seen.add(e.path().toString())) {
                    throw e;
                }
                repaired.add(e.getMessage());
                raw.node(e.path()).from(defaultNode.node(e.path()));
            }
        }
    }

    private boolean migrate(CommentedConfigurationNode raw) throws ConfigurateException {
        int from = raw.node(VERSION_KEY).getInt(0);
        if (from >= currentVersion) {
            return false;
        }
        Path backup = file.resolveSibling(file.getFileName() + ".v" + from + ".bak");
        try {
            if (!Files.exists(backup)) {
                Files.copy(file, backup);
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Failed to back up " + file.getFileName(), e);
        }
        for (MigrationStep step : migrations.subMap(from, true, currentVersion, false).values()) {
            step.migrate(raw);
        }
        raw.node(VERSION_KEY).set(currentVersion);
        logger.info(file.getFileName() + " migrated from v" + from + " to v" + currentVersion);
        return true;
    }

    private void crossValidate(T target, List<String> errors) {
        if (target instanceof Validatable validatable) {
            validatable.validate(errors);
        }
    }

    private CommentedConfigurationNode save(T target) {
        CommentedConfigurationNode root = loader.createNode();
        try {
            root = buildNode(target);
            StringWriter out = new StringWriter();
            yaml().sink(() -> new BufferedWriter(out)).build().save(root);
            byte[] bytes = CommentRenderer.render(out.toString(), root).getBytes(StandardCharsets.UTF_8);
            remember(bytes);

            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to save " + file.getFileName(), e);
        }
        return root;
    }

    private CommentedConfigurationNode buildNode(T target) throws SerializationException {
        Properties comments = comments(target);
        CommentedConfigurationNode root = loader.createNode(loader.defaultOptions().header(comments.getProperty("header")));
        root.set(type, target);
        CommentRenderer.inject(root, type, "", comments);
        return root;
    }

    private Properties comments(T target) {
        Properties props = new Properties();
        if (commentPrefix == null) {
            return props;
        }
        ClassLoader classLoader = type.getClassLoader();
        InputStream in = classLoader.getResourceAsStream(commentPrefix + "_" + language.apply(target) + ".properties");
        if (in == null) {
            in = classLoader.getResourceAsStream(commentPrefix + "_" + language.apply(newInstance()) + ".properties");
        }
        if (in != null) {
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                props.load(reader);
            } catch (IOException e) {
                logger.log(Level.WARNING, "Failed to load comment bundle", e);
            }
        }
        return props;
    }

    private void syncWatcher() {
        boolean enabled = autoReload.test(config);
        if (enabled && watcher == null) {
            watcher = new ConfigWatcher(file, dispatcher, logger, this::hotReload);
        } else if (!enabled && watcher != null) {
            close();
        }
    }

    private void hotReload() {
        ReloadResult result = reload();
        if (!result.success()) {
            logger.warning("[Config] Hot reload rejected: " + String.join("; ", result.errors()));
        } else if (!result.changes().isEmpty()) {
            logger.info("[Config] Hot reloaded (" + result.elapsedMs() + "ms): " + String.join(", ", result.changes()));
        }
    }

    private void remember(byte[] content) {
        if (watcher != null) {
            watcher.remember(content);
        }
    }

    private T newInstance() {
        try {
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot instantiate " + type.getName(), e);
        }
    }

    private static YamlConfigurationLoader.Builder yaml() {
        return YamlConfigurationLoader.builder().nodeStyle(NodeStyle.BLOCK).indent(2);
    }

    private static void diff(ConfigurationNode oldNode, ConfigurationNode newNode, String path, List<String> changes) {
        if (oldNode.isMap() && newNode.isMap()) {
            Set<String> keys = new TreeSet<>();
            oldNode.childrenMap().keySet().forEach(key -> keys.add(String.valueOf(key)));
            newNode.childrenMap().keySet().forEach(key -> keys.add(String.valueOf(key)));
            for (String key : keys) {
                diff(oldNode.node(key), newNode.node(key), path.isEmpty() ? key : path + "." + key, changes);
            }
        } else if (!Objects.equals(oldNode.raw(), newNode.raw())) {
            changes.add(path + " (" + oldNode.raw() + " -> " + newNode.raw() + ")");
        }
    }

    public static final class Builder<T> {
        private final Class<T> type;
        private final Path file;
        private int currentVersion = 1;
        private final NavigableMap<Integer, MigrationStep> migrations = new TreeMap<>();
        private Function<T, String> language = cfg -> null;
        private Predicate<T> autoReload = cfg -> false;
        private String commentPrefix;
        private Executor dispatcher = Runnable::run;
        private Logger logger = Logger.getLogger("ConfigurateNeko");

        private Builder(Class<T> type, Path file) {
            this.type = type;
            this.file = file;
        }

        /** Schema version written to {@code config-version}; older files are migrated on load. */
        public Builder<T> currentVersion(int currentVersion) {
            this.currentVersion = currentVersion;
            return this;
        }

        /** Registers a step migrating a file from {@code fromVersion} to {@code fromVersion + 1}. */
        public Builder<T> migration(int fromVersion, MigrationStep step) {
            migrations.put(fromVersion, step);
            return this;
        }

        /** Selects the comment bundle language from the loaded config. */
        public Builder<T> language(Function<T, String> language) {
            this.language = language;
            return this;
        }

        /** Enables file watching whenever the predicate holds for the current config. */
        public Builder<T> autoReload(Predicate<T> autoReload) {
            this.autoReload = autoReload;
            return this;
        }

        /** Loads comments from {@code <prefix>_<language>.properties} on the config class's class loader. */
        public Builder<T> comments(String prefix) {
            this.commentPrefix = prefix;
            return this;
        }

        /** Executor that runs hot reloads, e.g. the server main thread. */
        public Builder<T> dispatcher(Executor dispatcher) {
            this.dispatcher = dispatcher;
            return this;
        }

        public Builder<T> logger(Logger logger) {
            this.logger = logger;
            return this;
        }

        public ConfigManager<T> build() {
            return new ConfigManager<>(this);
        }
    }
}
