package me.happy.rustbeds.utils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.IntStream;

/** Exercises the filesystem worker independently of Paper. */
public final class AuditLogWriterChecks {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("rustbeds-audit-writer-");
        var warnings = new CopyOnWriteArrayList<String>();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                warnings.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        checkRetention(directory.resolve("retention"), logger);
        checkQueue(directory.resolve("queue"), logger, warnings);
        checkShutdownTimeout(directory.resolve("timeout"), logger, warnings);
        System.out.println("AUDIT_LOG_WRITER_CHECKS_PASSED " + directory);
    }

    private static void checkRetention(Path directory, Logger logger) throws Exception {
        var clock = new SimulatedClock(Instant.parse("2026-12-04T12:00:00Z"));
        var writer = new AuditLogWriter(directory, logger, clock, Duration.ofMillis(25));
        Files.createDirectories(directory);
        Path old = log(directory, "player-audit-2026-12-01.log", clock.instant().minus(Duration.ofDays(3)));
        Path boundary = log(directory, "admin-audit-2026-12-02.log", clock.instant().minus(Duration.ofDays(2)));
        Path unrelated = log(directory, "unrelated.log", clock.instant().minus(Duration.ofDays(9)));
        Path subdirectory = Files.createDirectory(directory.resolve("directory-audit-2026-11-01.log"));
        Path today = log(directory, "player-audit-2026-12-04.log", clock.instant());
        try {
            writer.scheduleRetention(true, 2);
            awaitDeletion(old);
            require(Files.exists(boundary) && Files.exists(unrelated) && Files.isDirectory(subdirectory),
                    "pruning preserves the exact cutoff and skips other files and directories");

            clock.advance(Duration.ofDays(1));
            Path tomorrow = log(directory, "player-audit-2026-12-05.log", clock.instant());
            awaitDeletion(boundary);
            require(Files.exists(today) && Files.exists(tomorrow),
                    "a scheduled pass ages out old logs without a reload and preserves both recent dates");

            writer.scheduleRetention(false, 2);
            var executor = executor(writer);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            require(executor.getQueue().isEmpty(), "disabling retention cancels its periodic task");
            clock.advance(Duration.ofDays(1).plusSeconds(1));
            require(Files.exists(today), "disabled retention keeps files even after they expire");
            writer.scheduleRetention(true, 2);
            writer.scheduleRetention(true, 2);
            awaitDeletion(today);
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            require(executor.getQueue().size() <= 1 && Files.exists(tomorrow), "reload leaves one scheduled pass");
        } finally {
            writer.shutdown();
        }
    }

    private static void checkQueue(Path directory, Logger logger, List<String> warnings) throws Exception {
        Files.createDirectories(directory.resolve("admin-audit-2026-12-04.log"));
        var writer = new AuditLogWriter(directory, logger, Clock.systemUTC());
        writer.append("admin-audit-2026-12-04.log", "unwritable");
        writer.append("admin-audit-2026-12-05.log", "recovered\n");
        executor(writer).submit(() -> {}).get(5, TimeUnit.SECONDS);
        require(warnings.stream().anyMatch(message -> message.contains("Could not write RustBeds audit log")),
                "an append failure is reported");

        CountDownLatch release = new CountDownLatch(1);
        executor(writer).execute(() -> waitOn(release));
        try {
            for (int index = 0; index < 1024; index++) {
                writer.append(index % 2 == 0 ? "player-audit-2026-12-04.log" : "player-audit-2026-12-05.log",
                        index + "\n");
            }
            writer.append("player-audit-2026-12-05.log", "overflow\n");
            require(warnings.stream().anyMatch(message -> message.contains("queue is full")),
                    "queue overflow is reported while the worker is blocked");
        } finally {
            release.countDown();
            writer.shutdown();
        }
        for (int offset = 0; offset < 2; offset++) {
            int start = offset;
            Path path = directory.resolve("player-audit-2026-12-0" + (4 + offset) + ".log");
            var expected = IntStream.range(0, 512).mapToObj(index -> Integer.toString(start + index * 2)).toList();
            require(Files.readAllLines(path).equals(expected), "shutdown drains each dated stream in order");
        }
        require(Files.readString(directory.resolve("admin-audit-2026-12-05.log")).equals("recovered\n"),
                "a later file can be written after an append failure");
        require(warnings.stream().anyMatch(message -> message.contains("dropped 1 audit entries")),
                "shutdown reports queue overflow count");
    }

    private static void checkShutdownTimeout(Path directory, Logger logger, List<String> warnings) throws Exception {
        var writer = new AuditLogWriter(directory, logger, Clock.systemUTC());
        CountDownLatch release = new CountDownLatch(1);
        executor(writer).execute(() -> waitOn(release));
        try {
            writer.append("admin-audit-2026-12-04.log", "still queued");
            writer.shutdown();
            require(warnings.stream().anyMatch(message -> message.contains("shutdown timed out. Discarded 1")),
                    "blocked file operations cannot wait indefinitely during shutdown and loss is reported");
            require(!Files.exists(directory), "the abandoned append was never started");
        } finally {
            release.countDown();
        }
    }

    private static ScheduledThreadPoolExecutor executor(AuditLogWriter writer) throws Exception {
        var field = AuditLogWriter.class.getDeclaredField("executor");
        field.setAccessible(true);
        return (ScheduledThreadPoolExecutor) field.get(writer);
    }

    private static Path log(Path directory, String fileName, Instant modified) throws Exception {
        Path file = Files.writeString(directory.resolve(fileName), "retention fixture");
        Files.setLastModifiedTime(file, FileTime.from(modified));
        return file;
    }

    private static void awaitDeletion(Path path) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Files.exists(path) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        require(!Files.exists(path), "scheduled retention removed " + path.getFileName());
    }

    private static void waitOn(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static final class SimulatedClock extends Clock {
        private final AtomicReference<Instant> instant;

        private SimulatedClock(Instant instant) {
            this.instant = new AtomicReference<>(instant);
        }

        void advance(Duration duration) {
            instant.updateAndGet(time -> time.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return instant.get();
        }
    }
}
