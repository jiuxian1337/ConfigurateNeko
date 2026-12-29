package cc.configurateneko.internal;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Debounced {@link WatchService} monitor with SHA-256 content-hash deduplication.
 */
public final class ConfigWatcher implements AutoCloseable {

    private final Path configFile;
    private final String fileName;
    private final long debounceMillis;
    private final Executor dispatcher;
    private final Logger logger;
    private final Runnable onTrigger;

    private volatile byte[] knownHash;
    private volatile boolean running;
    private WatchService watchService;
    private Thread watchThread;
    private ScheduledThreadPoolExecutor debounceExecutor;
    private ScheduledFuture<?> pendingTask;

    public ConfigWatcher(
            Path configFile,
            long debounceMillis,
            Executor dispatcher,
            Logger logger,
            Runnable onTrigger
    ) {
        this.configFile = configFile;
        this.fileName = configFile.getFileName().toString();
        this.debounceMillis = debounceMillis;
        this.dispatcher = dispatcher;
        this.logger = logger;
        this.onTrigger = onTrigger;
    }

    public synchronized void start(byte[] currentHash) {
        this.knownHash = currentHash;
        if (running) {
            return;
        }
        try {
            Path dir = configFile.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            this.watchService = FileSystems.getDefault().newWatchService();
            if (dir != null) {
                WatchEvent.Kind<?>[] kinds = {
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE
                };
                WatchEvent.Modifier highSensitivity = loadHighSensitivityModifier();
                if (highSensitivity != null) {
                    dir.register(watchService, kinds, highSensitivity);
                } else {
                    dir.register(watchService, kinds);
                }
            }
            this.debounceExecutor = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "ConfigurateNeko-Debounce-" + fileName);
                t.setDaemon(true);
                return t;
            });
            this.debounceExecutor.setRemoveOnCancelPolicy(true);
            this.running = true;
            this.watchThread = new Thread(this::watchLoop, "ConfigurateNeko-Watch-" + fileName);
            this.watchThread.setDaemon(true);
            this.watchThread.start();
        } catch (IOException e) {
            logger.log(Level.WARNING, "Failed to start config watcher for " + fileName, e);
            close();
        }
    }

    public void updateKnownHash(byte[] hash) {
        this.knownHash = hash;
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public synchronized void close() {
        running = false;
        if (pendingTask != null) {
            pendingTask.cancel(false);
            pendingTask = null;
        }
        if (debounceExecutor != null) {
            debounceExecutor.shutdownNow();
            debounceExecutor = null;
        }
        if (watchService != null) {
            try {
                watchService.close();
            } catch (IOException ignored) {
            }
            watchService = null;
        }
        if (watchThread != null) {
            watchThread.interrupt();
            watchThread = null;
        }
    }

    private void watchLoop() {
        while (running && watchService != null && !Thread.currentThread().isInterrupted()) {
            WatchKey key;
            try {
                key = watchService.take();
            } catch (InterruptedException | ClosedWatchServiceException e) {
                return;
            }

            boolean matched = false;
            for (WatchEvent<?> event : key.pollEvents()) {
                if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                    matched = true;
                    break;
                }
                if (event.context() instanceof Path changed && fileName.equals(changed.toString())) {
                    matched = true;
                }
            }
            if (!key.reset()) {
                return;
            }
            if (!matched) {
                continue;
            }
            scheduleReload();
        }
    }

    private synchronized void scheduleReload() {
        if (!running || debounceExecutor == null) {
            return;
        }
        if (pendingTask != null) {
            pendingTask.cancel(false);
        }
        pendingTask = debounceExecutor.schedule(() -> {
            if (!running) {
                return;
            }
            byte[] currentHash = hashFile(configFile);
            if (currentHash != null && knownHash != null && MessageDigest.isEqual(currentHash, knownHash)) {
                return;
            }
            dispatcher.execute(() -> {
                if (running) {
                    onTrigger.run();
                }
            });
        }, debounceMillis, TimeUnit.MILLISECONDS);
    }

    private static WatchEvent.Modifier loadHighSensitivityModifier() {
        try {
            Class<?> cls = Class.forName("com.sun.nio.file.SensitivityWatchEventModifier");
            Object high = cls.getField("HIGH").get(null);
            if (high instanceof WatchEvent.Modifier modifier) {
                return modifier;
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }

    public static byte[] hashFile(Path path) {
        try {
            if (!Files.exists(path)) {
                return null;
            }
            return hashBytes(Files.readAllBytes(path));
        } catch (IOException e) {
            return null;
        }
    }

    public static byte[] hashBytes(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
