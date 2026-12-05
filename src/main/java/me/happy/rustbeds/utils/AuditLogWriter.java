package me.happy.rustbeds.utils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

final class AuditLogWriter {
    private static final int MAX_PENDING_ENTRIES = 1024;
    private static final int SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final Path directory;
    private final Logger logger;
    private final Clock clock;
    private final Duration retentionInterval;
    private final ScheduledThreadPoolExecutor executor;
    private final Semaphore pendingEntries = new Semaphore(MAX_PENDING_ENTRIES);
    private final AtomicLong droppedEntries = new AtomicLong();
    private ScheduledFuture<?> retentionTask;

    AuditLogWriter(Path directory, Logger logger, Clock clock) {
        this(directory, logger, clock, Duration.ofHours(1));
    }

    AuditLogWriter(Path directory, Logger logger, Clock clock, Duration retentionInterval) {
        this.directory = directory;
        this.logger = logger;
        this.clock = clock;
        this.retentionInterval = retentionInterval;
        executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread worker = new Thread(task, "RustBeds audit log");
            worker.setDaemon(true);
            return worker;
        });
        executor.setRemoveOnCancelPolicy(true);
    }

    void scheduleRetention(boolean enabled, int retentionDays) {
        cancelRetention();
        if (enabled) {
            retentionTask = executor.scheduleWithFixedDelay(() -> pruneOldLogs(retentionDays),
                    0, retentionInterval.toNanos(), TimeUnit.NANOSECONDS);
        }
    }

    void append(String fileName, String entry) {
        if (!pendingEntries.tryAcquire()) {
            if (droppedEntries.getAndIncrement() == 0) {
                logger.warning("RustBeds audit log queue is full. New audit entries are being dropped when it is full.");
            }
            return;
        }

        try {
            executor.execute(() -> {
                try {
                    Files.createDirectories(directory);
                    Files.writeString(directory.resolve(fileName), entry, StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException | SecurityException exception) {
                    logger.warning("Could not write RustBeds audit log " + fileName + ": " + exception.getMessage());
                } finally {
                    pendingEntries.release();
                }
            });
        } catch (RejectedExecutionException exception) {
            pendingEntries.release();
            logger.warning("RustBeds audit writer is stopping. An entry for " + fileName + " was dropped.");
        }
    }

    private void pruneOldLogs(int retentionDays) {
        Instant cutoff = clock.instant().minus(Duration.ofDays(retentionDays));
        try {
            Files.createDirectories(directory);
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*-audit-*.log")) {
                for (Path path : stream) {
                    try {
                        if (Files.isRegularFile(path) && Files.getLastModifiedTime(path).toInstant().isBefore(cutoff)) {
                            Files.deleteIfExists(path);
                        }
                    } catch (IOException | SecurityException exception) {
                        logger.warning("Could not prune RustBeds audit log " + path + ": " + exception.getMessage());
                    }
                }
            }
        } catch (IOException | DirectoryIteratorException | SecurityException exception) {
            logger.warning("Could not scan RustBeds audit logs in " + directory + ": " + exception.getMessage());
        }
    }

    private void cancelRetention() {
        if (retentionTask != null) {
            retentionTask.cancel(false);
            retentionTask = null;
        }
    }

    void shutdown() {
        cancelRetention();
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                abandonPendingEntries("timed out");
            }
        } catch (InterruptedException exception) {
            abandonPendingEntries("was interrupted");
            Thread.currentThread().interrupt();
        }
        long dropped = droppedEntries.get();
        if (dropped > 0) {
            logger.warning("RustBeds dropped " + dropped + " audit entries because the audit log queue was full.");
        }
    }

    private void abandonPendingEntries(String reason) {
        int abandoned = executor.shutdownNow().size();
        logger.warning("RustBeds audit log shutdown " + reason + ". Discarded " + abandoned
                + " queued audit entries. An in-progress file operation may be incomplete.");
    }
}
