package cc.configurateneko;

import cc.configurateneko.internal.CommentRenderer;
import cc.configurateneko.internal.ConfigValidator;
import cc.configurateneko.internal.ConfigWatcher;
import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.serialize.TypeSerializerCollection;
import org.spongepowered.configurate.yaml.NodeStyle;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Strongly-typed YAML configuration manager powered by Configurate, featuring schema migration,
 * annotation &amp; custom validation, localized comments, atomic writes, structural diffs, and
 * hash-deduplicated hot reload.
 */
public final class ConfigManager<T> implements AutoCloseable {

    public record ReloadResult<T>(
            boolean success,
            List<String> changes,
            List<String> errors,
            long elapsedMs,
            T config
    ) {}

    private final Class<T> configClass;
    private final Path configFile;
    private final Supplier<T> defaultFactory;
    private final String versionKey;
    private final int currentVersion;
    private final NavigableMap<Integer, MigrationStep> migrations;
    private final Function<T, String> languageExtractor;
    private final Predicate<T> autoReloadExtractor;
    private final Function<String, Properties> commentBundleLoader;
    private final Executor dispatcher;
    private final Logger logger;
    private final long debounceMillis;
    private final List<BiConsumer<T, List<String>>> customValidators;
    private final List<Consumer<ReloadResult<T>>> reloadListeners;
    private final YamlConfigurationLoader loader;

    private volatile T config;
    private CommentedConfigurationNode lastNode;
    private ConfigWatcher watcher;

    private ConfigManager(Builder<T> builder) {
        this.configClass = builder.configClass;
        this.configFile = builder.configFile;
        this.defaultFactory = builder.defaultFactory != null
                ? builder.defaultFactory
                : () -> instantiateDefault(builder.configClass);
        this.versionKey = builder.versionKey;
        this.currentVersion = builder.currentVersion;
        this.migrations = new TreeMap<>(builder.migrations);
        this.languageExtractor = builder.languageExtractor;
        this.autoReloadExtractor = builder.autoReloadExtractor;
        this.commentBundleLoader = builder.commentBundleLoader != null
                ? builder.commentBundleLoader
                : defaultResourceBundleLoader(builder.commentPrefix, builder.fallbackLanguage, builder.resourceClassLoader);
        this.dispatcher = builder.dispatcher != null ? builder.dispatcher : Runnable::run;
        this.logger = builder.logger != null ? builder.logger : Logger.getLogger("ConfigurateNeko");
        this.debounceMillis = builder.debounceMillis;
        this.customValidators = List.copyOf(builder.customValidators);
        this.reloadListeners = new CopyOnWriteArrayList<>(builder.reloadListeners);

        TypeSerializerCollection.Builder serializerBuilder = TypeSerializerCollection.defaults().childBuilder()
                .register(Duration.class, new cc.configurateneko.serializer.DurationSerializer());
        if (builder.serializerCustomizer != null) {
            builder.serializerCustomizer.accept(serializerBuilder);
        }
        TypeSerializerCollection serializers = serializerBuilder.build();

        this.loader = YamlConfigurationLoader.builder()
                .path(configFile)
                .nodeStyle(NodeStyle.BLOCK)
                .indent(2)
                .defaultOptions(opts -> opts.serializers(serializers))
                .build();
    }

    public static <T> Builder<T> builder(Class<T> configClass, Path configFile) {
        return new Builder<>(configClass, configFile);
    }

    public T getConfig() {
        return config;
    }

    public synchronized boolean isWatching() {
        return watcher != null && watcher.isRunning();
    }

    public void addReloadListener(Consumer<ReloadResult<T>> listener) {
        reloadListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    public synchronized void init() {
        try {
            Path parent = configFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to create config directory for " + configFile, e);
        }

        if (!Files.exists(configFile)) {
            this.config = defaultFactory.get();
            this.lastNode = saveInternal(this.config);
            logger.info("Generated default " + configFile.getFileName());
        } else {
            loadInitial();
        }

        if (autoReloadExtractor.test(this.config)) {
            startWatcher();
        }
    }

    private void loadInitial() {
        try {
            CommentedConfigurationNode raw = loader.load();
            int oldVersion = raw.node(versionKey).getInt(0);
            boolean migrated = false;
            if (oldVersion < currentVersion) {
                backup(oldVersion);
                applyMigrations(raw, oldVersion);
                migrated = true;
            }

            T defaults = defaultFactory.get();
            CommentedConfigurationNode defaultNode = buildAnnotatedNode(defaults);
            boolean missingKeys = ConfigValidator.hasMissingNodes(raw, defaultNode);

            T loaded = raw.get(configClass, defaultFactory.get());
            List<String> annotationErrors = new ArrayList<>();
            ConfigValidator.validate(loaded, "", defaults, annotationErrors);
            for (String error : annotationErrors) {
                logger.warning("[Config] Validation repaired to default: " + error);
            }

            List<String> customErrors = new ArrayList<>();
            runCustomValidators(loaded, customErrors);
            if (!customErrors.isEmpty()) {
                for (String error : customErrors) {
                    logger.warning("[Config] Validation failed: " + error);
                }
                logger.warning("[Config] Falling back to default config in memory due to custom validation failure");
                loaded = defaults;
            }

            this.config = loaded;

            if (migrated || missingKeys) {
                this.lastNode = saveInternal(loaded);
                if (migrated) {
                    logger.info(configFile.getFileName() + " migrated from v" + oldVersion + " to v" + currentVersion);
                }
            } else {
                this.lastNode = buildAnnotatedNode(loaded);
                updateWatcherHash(ConfigWatcher.hashFile(configFile));
            }
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to read " + configFile.getFileName() + ", using defaults in memory", e);
            this.config = defaultFactory.get();
            this.lastNode = loader.createNode();
        }
    }

    public synchronized ReloadResult<T> reload() {
        long start = System.currentTimeMillis();
        if (!Files.exists(configFile)) {
            this.config = defaultFactory.get();
            this.lastNode = saveInternal(this.config);
            ReloadResult<T> result = new ReloadResult<>(
                    true,
                    List.of("<created default>"),
                    Collections.emptyList(),
                    System.currentTimeMillis() - start,
                    this.config
            );
            notifyListeners(result);
            return result;
        }

        byte[] currentHash = ConfigWatcher.hashFile(configFile);
        try {
            CommentedConfigurationNode raw = loader.load();
            int oldVersion = raw.node(versionKey).getInt(0);
            boolean migrated = false;
            if (oldVersion < currentVersion) {
                backup(oldVersion);
                applyMigrations(raw, oldVersion);
                migrated = true;
            }

            T candidate = raw.get(configClass, defaultFactory.get());
            List<String> errors = new ArrayList<>();
            ConfigValidator.validate(candidate, "", null, errors);
            runCustomValidators(candidate, errors);

            if (!errors.isEmpty()) {
                updateWatcherHash(currentHash);
                return new ReloadResult<>(
                        false,
                        Collections.emptyList(),
                        Collections.unmodifiableList(errors),
                        System.currentTimeMillis() - start,
                        this.config
                );
            }

            CommentedConfigurationNode nextNode = buildAnnotatedNode(candidate);
            List<String> changes = new ArrayList<>();
            if (lastNode != null) {
                diffNodes(lastNode, nextNode, "", changes);
            }

            boolean wasAutoReload = this.config != null && autoReloadExtractor.test(this.config);
            String oldLang = this.config == null ? null : languageExtractor.apply(this.config);
            boolean langChanged = !Objects.equals(oldLang, languageExtractor.apply(candidate));

            this.config = candidate;
            if (migrated || langChanged) {
                this.lastNode = saveInternal(candidate);
            } else {
                this.lastNode = nextNode;
                updateWatcherHash(currentHash);
            }

            boolean nowAutoReload = autoReloadExtractor.test(candidate);
            if (!wasAutoReload && nowAutoReload) {
                startWatcher();
            } else if (wasAutoReload && !nowAutoReload) {
                stopWatcher();
            }

            ReloadResult<T> result = new ReloadResult<>(
                    true,
                    Collections.unmodifiableList(changes),
                    Collections.emptyList(),
                    System.currentTimeMillis() - start,
                    candidate
            );
            notifyListeners(result);
            return result;
        } catch (IOException e) {
            updateWatcherHash(currentHash);
            return new ReloadResult<>(
                    false,
                    Collections.emptyList(),
                    List.of("YAML parse failed: " + e.getMessage()),
                    System.currentTimeMillis() - start,
                    this.config
            );
        }
    }

    /**
     * Applies a transactional mutation to a deep copy of the active config, validates it,
     * and persists to disk atomically if valid.
     */
    public synchronized ReloadResult<T> mutate(Consumer<T> mutator) {
        Objects.requireNonNull(mutator, "mutator");
        long start = System.currentTimeMillis();
        try {
            CommentedConfigurationNode snapshot = buildAnnotatedNode(this.config != null ? this.config : defaultFactory.get());
            T candidate = snapshot.get(configClass, defaultFactory.get());
            mutator.accept(candidate);

            List<String> errors = new ArrayList<>();
            ConfigValidator.validate(candidate, "", null, errors);
            runCustomValidators(candidate, errors);
            if (!errors.isEmpty()) {
                return new ReloadResult<>(
                        false,
                        Collections.emptyList(),
                        Collections.unmodifiableList(errors),
                        System.currentTimeMillis() - start,
                        this.config
                );
            }

            CommentedConfigurationNode nextNode = buildAnnotatedNode(candidate);
            List<String> changes = new ArrayList<>();
            if (lastNode != null) {
                diffNodes(lastNode, nextNode, "", changes);
            }

            boolean wasAutoReload = this.config != null && autoReloadExtractor.test(this.config);
            this.config = candidate;
            this.lastNode = saveInternal(candidate);

            boolean nowAutoReload = autoReloadExtractor.test(candidate);
            if (!wasAutoReload && nowAutoReload) {
                startWatcher();
            } else if (wasAutoReload && !nowAutoReload) {
                stopWatcher();
            }

            ReloadResult<T> result = new ReloadResult<>(
                    true,
                    Collections.unmodifiableList(changes),
                    Collections.emptyList(),
                    System.currentTimeMillis() - start,
                    candidate
            );
            notifyListeners(result);
            return result;
        } catch (IOException e) {
            return new ReloadResult<>(
                    false,
                    Collections.emptyList(),
                    List.of("Mutation failed: " + e.getMessage()),
                    System.currentTimeMillis() - start,
                    this.config
            );
        }
    }

    public synchronized void save() {
        if (config != null) {
            this.lastNode = saveInternal(config);
        }
    }

    public synchronized void shutdown() {
        stopWatcher();
    }

    @Override
    public void close() {
        shutdown();
    }

    private CommentedConfigurationNode saveInternal(T target) {
        try {
            CommentedConfigurationNode root = buildAnnotatedNode(target);
            StringWriter sw = new StringWriter();
            YamlConfigurationLoader stringLoader = YamlConfigurationLoader.builder()
                    .sink(() -> new BufferedWriter(sw))
                    .nodeStyle(NodeStyle.BLOCK)
                    .indent(2)
                    .defaultOptions(opts -> opts.serializers(loader.defaultOptions().serializers()))
                    .build();
            stringLoader.save(root);

            String rendered = CommentRenderer.renderWithComments(sw.toString(), root);
            byte[] bytes = rendered.getBytes(StandardCharsets.UTF_8);
            updateWatcherHash(ConfigWatcher.hashBytes(bytes));

            Path tmp = configFile.resolveSibling(configFile.getFileName() + ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, configFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return root;
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to save " + configFile.getFileName(), e);
            return loader.createNode();
        }
    }

    private CommentedConfigurationNode buildAnnotatedNode(T target) throws IOException {
        Properties comments = commentBundleLoader.apply(languageExtractor.apply(target));
        CommentedConfigurationNode root = loader.createNode(
                loader.defaultOptions().header(comments.getProperty("header", ""))
        );
        root.set(configClass, target);
        CommentRenderer.injectComments(root, configClass, "", comments);
        return root;
    }

    private void backup(int version) {
        Path backupPath = configFile.resolveSibling(configFile.getFileName() + ".v" + version + ".bak");
        try {
            if (!Files.exists(backupPath)) {
                Files.copy(configFile, backupPath);
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Failed to create config backup: " + backupPath.getFileName(), e);
        }
    }

    private void applyMigrations(CommentedConfigurationNode root, int fromVersion) throws ConfigurateException {
        for (Map.Entry<Integer, MigrationStep> entry : migrations.tailMap(fromVersion, true).entrySet()) {
            if (entry.getKey() >= currentVersion) {
                break;
            }
            entry.getValue().migrate(root);
        }
        root.node(versionKey).set(currentVersion);
    }

    private void runCustomValidators(T target, List<String> errors) {
        if (target instanceof Validatable validatable) {
            validatable.validate(errors);
        }
        for (BiConsumer<T, List<String>> validator : customValidators) {
            validator.accept(target, errors);
        }
    }

    private void notifyListeners(ReloadResult<T> result) {
        for (Consumer<ReloadResult<T>> listener : reloadListeners) {
            try {
                listener.accept(result);
            } catch (Exception e) {
                logger.log(Level.WARNING, "Reload listener threw an exception", e);
            }
        }
    }

    private void startWatcher() {
        if (watcher == null) {
            watcher = new ConfigWatcher(
                    configFile,
                    debounceMillis,
                    dispatcher,
                    logger,
                    () -> {
                        ReloadResult<T> result = reload();
                        if (!result.success()) {
                            logger.warning("[Config] Auto hot-reload rejected: " + String.join("; ", result.errors()));
                        } else if (!result.changes().isEmpty()) {
                            logger.info("[Config] Hot-reloaded (" + result.elapsedMs() + "ms): " + String.join(", ", result.changes()));
                        }
                    }
            );
        }
        watcher.start(ConfigWatcher.hashFile(configFile));
    }

    private void stopWatcher() {
        if (watcher != null) {
            watcher.close();
            watcher = null;
        }
    }

    private void updateWatcherHash(byte[] hash) {
        if (watcher != null && hash != null) {
            watcher.updateKnownHash(hash);
        }
    }

    private static void diffNodes(ConfigurationNode oldNode, ConfigurationNode newNode, String path, List<String> changes) {
        if (oldNode.isMap() && newNode.isMap()) {
            TreeSet<Object> keys = new TreeSet<>(Comparator.comparing(String::valueOf));
            keys.addAll(oldNode.childrenMap().keySet());
            keys.addAll(newNode.childrenMap().keySet());
            for (Object key : keys) {
                String childPath = path.isEmpty() ? String.valueOf(key) : path + "." + key;
                diffNodes(oldNode.node(key), newNode.node(key), childPath, changes);
            }
            return;
        }
        if (!Objects.equals(oldNode.raw(), newNode.raw())) {
            changes.add(path + " (" + oldNode.raw() + " -> " + newNode.raw() + ")");
        }
    }

    private static Function<String, Properties> defaultResourceBundleLoader(
            String prefix,
            String fallbackLanguage,
            ClassLoader classLoader
    ) {
        return language -> {
            Properties props = new Properties();
            if (prefix == null || prefix.isEmpty()) {
                return props;
            }
            String normalized = language == null ? fallbackLanguage : language.trim();
            String primary = prefix + "_" + normalized + ".properties";
            String fallback = prefix + "_" + fallbackLanguage + ".properties";
            try (InputStream in = openResource(classLoader, primary, fallback)) {
                if (in != null) {
                    props.load(new InputStreamReader(in, StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
            }
            return props;
        };
    }

    private static InputStream openResource(ClassLoader loader, String primary, String fallback) {
        ClassLoader effective = loader != null ? loader : ConfigManager.class.getClassLoader();
        InputStream stream = effective.getResourceAsStream(primary);
        return stream != null ? stream : effective.getResourceAsStream(fallback);
    }

    private static <T> T instantiateDefault(Class<T> type) {
        try {
            var ctor = type.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot instantiate default config of type " + type.getName(), e);
        }
    }

    public static final class Builder<T> {
        private final Class<T> configClass;
        private final Path configFile;
        private Supplier<T> defaultFactory;
        private String versionKey = "config-version";
        private int currentVersion = 1;
        private final NavigableMap<Integer, MigrationStep> migrations = new TreeMap<>();
        private Function<T, String> languageExtractor = cfg -> "zh_CN";
        private Predicate<T> autoReloadExtractor = cfg -> true;
        private String commentPrefix = "comments";
        private String fallbackLanguage = "zh_CN";
        private ClassLoader resourceClassLoader;
        private Function<String, Properties> commentBundleLoader;
        private Executor dispatcher;
        private Logger logger;
        private long debounceMillis = 300L;
        private Consumer<TypeSerializerCollection.Builder> serializerCustomizer;
        private final List<BiConsumer<T, List<String>>> customValidators = new ArrayList<>();
        private final List<Consumer<ReloadResult<T>>> reloadListeners = new ArrayList<>();

        private Builder(Class<T> configClass, Path configFile) {
            this.configClass = Objects.requireNonNull(configClass, "configClass");
            this.configFile = Objects.requireNonNull(configFile, "configFile");
            this.resourceClassLoader = configClass.getClassLoader();
        }

        public Builder<T> defaultFactory(Supplier<T> defaultFactory) {
            this.defaultFactory = Objects.requireNonNull(defaultFactory, "defaultFactory");
            return this;
        }

        public Builder<T> versionKey(String versionKey) {
            this.versionKey = Objects.requireNonNull(versionKey, "versionKey");
            return this;
        }

        public Builder<T> currentVersion(int currentVersion) {
            this.currentVersion = currentVersion;
            return this;
        }

        public Builder<T> migration(int fromVersion, MigrationStep step) {
            this.migrations.put(fromVersion, Objects.requireNonNull(step, "step"));
            return this;
        }

        public Builder<T> languageExtractor(Function<T, String> languageExtractor) {
            this.languageExtractor = Objects.requireNonNull(languageExtractor, "languageExtractor");
            return this;
        }

        public Builder<T> autoReloadExtractor(Predicate<T> autoReloadExtractor) {
            this.autoReloadExtractor = Objects.requireNonNull(autoReloadExtractor, "autoReloadExtractor");
            return this;
        }

        public Builder<T> commentResource(String prefix, ClassLoader classLoader) {
            this.commentPrefix = prefix;
            this.resourceClassLoader = classLoader;
            return this;
        }

        public Builder<T> fallbackLanguage(String fallbackLanguage) {
            this.fallbackLanguage = Objects.requireNonNull(fallbackLanguage, "fallbackLanguage");
            return this;
        }

        public Builder<T> commentBundleLoader(Function<String, Properties> commentBundleLoader) {
            this.commentBundleLoader = Objects.requireNonNull(commentBundleLoader, "commentBundleLoader");
            return this;
        }

        public Builder<T> dispatcher(Executor dispatcher) {
            this.dispatcher = Objects.requireNonNull(dispatcher, "dispatcher");
            return this;
        }

        public Builder<T> logger(Logger logger) {
            this.logger = Objects.requireNonNull(logger, "logger");
            return this;
        }

        public Builder<T> debounceMillis(long debounceMillis) {
            if (debounceMillis < 0) {
                throw new IllegalArgumentException("debounceMillis must be >= 0");
            }
            this.debounceMillis = debounceMillis;
            return this;
        }

        public Builder<T> serializers(Consumer<TypeSerializerCollection.Builder> serializerCustomizer) {
            this.serializerCustomizer = Objects.requireNonNull(serializerCustomizer, "serializerCustomizer");
            return this;
        }

        public Builder<T> validator(BiConsumer<T, List<String>> validator) {
            this.customValidators.add(Objects.requireNonNull(validator, "validator"));
            return this;
        }

        public Builder<T> onReload(Consumer<ReloadResult<T>> listener) {
            this.reloadListeners.add(Objects.requireNonNull(listener, "listener"));
            return this;
        }

        public ConfigManager<T> build() {
            return new ConfigManager<>(this);
        }
    }
}
