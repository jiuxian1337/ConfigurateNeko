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
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Watches a single file and dispatches {@code onChange} after a debounce, only when its content differs from the last known content.
 */
public final class ConfigWatcher implements AutoCloseable {

    private static final long DEBOUNCE_MILLIS = 300L;

    private final Path file;
    private final Executor dispatcher;
    private final Runnable onChange;
    private final ScheduledExecutorService scheduler;
    private volatile byte[] knownContent;
    private volatile boolean running = true;
    private WatchService watchService;
    private ScheduledFuture<?> pending;

    public ConfigWatcher(Path file, Executor dispatcher, Logger logger, Runnable onChange) {
        this.file = file.toAbsolutePath();
        this.dispatcher = dispatcher;
        this.onChange = onChange;
        this.knownContent = read(this.file);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "ConfigurateNeko-Debounce"));
        try {
            watchService = FileSystems.getDefault().newWatchService();
            this.file.getParent().register(
                    watchService,
                    new WatchEvent.Kind<?>[]{StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE},
                    highSensitivity()
            );
            daemon(this::loop, "ConfigurateNeko-Watch").start();
        } catch (IOException e) {
            logger.log(Level.WARNING, "Failed to watch " + file, e);
            close();
        }
    }

    public void remember(byte[] content) {
        knownContent = content;
    }

    @Override
    public synchronized void close() {
        running = false;
        scheduler.shutdownNow();
        try {
            if (watchService != null) {
                watchService.close();
            }
        } catch (IOException ignored) {
        }
    }

    /** Reads the file, or returns {@code null} if it cannot be read. */
    public static byte[] read(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            return null;
        }
    }

    private void loop() {
        try {
            while (running) {
                WatchKey key = watchService.take();
                boolean hit = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    hit |= event.kind() == StandardWatchEventKinds.OVERFLOW || file.getFileName().equals(event.context());
                }
                if (!key.reset()) {
                    return;
                }
                if (hit) {
                    schedule();
                }
            }
        } catch (InterruptedException | ClosedWatchServiceException ignored) {
        }
    }

    private synchronized void schedule() {
        if (!running) {
            return;
        }
        if (pending != null) {
            pending.cancel(false);
        }
        pending = scheduler.schedule(() -> {
            if (running && !Arrays.equals(read(file), knownContent)) {
                dispatcher.execute(() -> {
                    if (running) {
                        onChange.run();
                    }
                });
            }
        }, DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS);
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    /** Shortens the polling interval of the JDK's polling watch service (used on macOS); ignored elsewhere. */
    private static WatchEvent.Modifier[] highSensitivity() {
        try {
            return new WatchEvent.Modifier[]{(WatchEvent.Modifier) Class.forName("com.sun.nio.file.SensitivityWatchEventModifier").getField("HIGH").get(null)};
        } catch (ReflectiveOperationException e) {
            return new WatchEvent.Modifier[0];
        }
    }
}
