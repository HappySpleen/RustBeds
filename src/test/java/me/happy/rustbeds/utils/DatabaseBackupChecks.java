package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class DatabaseBackupChecks {
    private static final String BEFORE_UPDATE = "backups.database.backup-before-update";
    private static final String INTERVAL = "backups.database.backup-interval-days";

    private final RustBeds plugin;
    private final Path database;
    private final Path backups;
    private final Method scheduledBackup;

    private DatabaseBackupChecks(RustBeds plugin, Path directory) throws ReflectiveOperationException {
        this.plugin = plugin;
        database = directory.resolve("respawn-points.db");
        backups = directory.resolve("backups/DB");
        scheduledBackup = BackupManager.class.getDeclaredMethod("runScheduledDatabaseBackup",
                LocalDate.class, int.class, int.class);
        scheduledBackup.setAccessible(true);
    }

    public static void run(RustBeds plugin) throws Exception {
        var originalFolder = plugin.getDataFolder();
        var directory = Files.createTempDirectory(originalFolder.toPath(), "database backup # %23 %25 % '");
        var dataFolder = JavaPlugin.class.getDeclaredField("dataFolder");
        dataFolder.setAccessible(true);
        var config = plugin.getConfig();
        Object previousUpdate = config.get(BEFORE_UPDATE);
        Object previousInterval = config.get(INTERVAL);
        dataFolder.set(plugin, directory.toFile());
        try {
            config.set(BEFORE_UPDATE, true);
            new DatabaseBackupChecks(plugin, directory).run();
        } finally {
            config.set(BEFORE_UPDATE, previousUpdate);
            config.set(INTERVAL, previousInterval);
            dataFolder.set(plugin, originalFolder);
        }
    }

    private void run() throws Exception {
        LocalDate firstDay = LocalDate.now().minusDays(10);
        LocalDate dueDay = firstDay.plusDays(2);
        Path firstBackup = scheduled(firstDay);
        Path dueBackup = scheduled(dueDay);
        var manager = new BackupManager(plugin);
        try (Connection writer = open(database)) {
            execute(writer, "CREATE TABLE player_beds (id INTEGER PRIMARY KEY, name TEXT)");
            execute(writer, "PRAGMA journal_mode=WAL");
            execute(writer, "PRAGMA wal_autocheckpoint=0");
            execute(writer, "INSERT INTO player_beds VALUES (1, 'committed before backup')");
            require(Files.size(database.resolveSibling("respawn-points.db-wal")) > 32,
                    "fixture has uncheckpointed committed WAL data");
            writer.setAutoCommit(false);
            execute(writer, "INSERT INTO player_beds VALUES (2, 'uncommitted')");
            checkSchedule(manager, firstDay);
            require(rows(firstBackup).equals(List.of("committed before backup")),
                    "standalone snapshot contains committed WAL data and excludes the open transaction");
            writer.rollback();
            writer.setAutoCommit(true);
            execute(writer, "INSERT INTO player_beds VALUES (2, 'committed after backup')");

            checkSchedule(manager, firstDay.plusDays(1));
            require(Files.notExists(scheduled(firstDay.plusDays(1))) && Files.isRegularFile(firstBackup),
                    "the same running manager waits until the configured interval");

            Files.createDirectory(dueBackup);
            Path blocker = Files.writeString(dueBackup.resolve("blocker"), "atomic rename cannot replace this directory");
            checkSchedule(manager, dueDay);
            require(Files.isDirectory(dueBackup) && Files.isRegularFile(firstBackup),
                    "failed publication leaves the old verified backup intact");
            try (var files = Files.list(backups)) {
                require(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
                        "failed publication removed its staged snapshot");
            }
            Files.delete(blocker);
            Files.delete(dueBackup);

            Path interrupted = Files.writeString(backups.resolve("." + dueBackup.getFileName() + "-crash.tmp"), "partial");
            Files.copy(database, dueBackup);
            Files.writeString(backups.resolve("backup-state.yml"),
                    "last-plugin-version: older\nlast-scheduled-backup-date: " + dueDay + "\n");
            var restarted = new BackupManager(plugin);
            checkSchedule(restarted, dueDay);
            require(rows(dueBackup).equals(List.of("committed before backup", "committed after backup"))
                            && Files.notExists(firstBackup) && Files.isRegularFile(interrupted),
                    "restart ignores an interrupted stage and replaces an unsafe WAL copy before pruning");

            execute(writer, "INSERT INTO player_beds VALUES (3, 'committed after restart')");
            checkSchedule(new BackupManager(plugin), dueDay);
            require(rows(dueBackup).size() == 2, "restart verified and reused today's complete backup");

            Path damagedBackup = scheduled(dueDay.plusDays(2));
            Files.copy(dueBackup, damagedBackup);
            try (FileChannel channel = FileChannel.open(damagedBackup, StandardOpenOption.WRITE)) {
                channel.truncate(100);
            }
            checkSchedule(restarted, dueDay.plusDays(2));
            require(rows(damagedBackup).size() == 3 && Files.notExists(dueBackup),
                    "a truncated database with a SQLite header failed verification and was replaced");

            upgradeBackup(writer, restarted);
            checkAsyncSchedule();
            if (File.separatorChar == '\\') {
                checkWindowsPaths();
            }
        }
    }

    private void checkWindowsPaths() throws Exception {
        Method snapshot = BackupManager.class.getDeclaredMethod("writeDatabaseSnapshot", Path.class, Path.class);
        snapshot.setAccessible(true);
        Method verify = BackupManager.class.getDeclaredMethod("verifyDatabaseSnapshot", Path.class);
        verify.setAccessible(true);

        Path fixtureRoot = backups.getParent().toAbsolutePath();
        // The published file fits SQLite's immutable open here, but the old stage exceeded the native limit.
        Path nearBoundary = windowsDirectory(fixtureRoot, 220);
        Path backup = nearBoundary.resolve("respawn-points-v1.11.4-SNAPSHOT.db");
        callSnapshotMethod(snapshot, database, backup);
        require(rows(backup).equals(List.of("committed before backup", "committed after backup",
                        "committed after restart", "committed after version change")),
                "the short same-directory stage captured committed WAL rows near the native path limit");
        callSnapshotMethod(verify, backup);
        try (var files = Files.list(nearBoundary)) {
            require(files.toList().equals(List.of(backup)), "only the final backup remains after publication");
        }

        Path tooDeep = windowsDirectory(fixtureRoot, 270);
        Path blockedBackup = tooDeep.resolve("backup.db");
        requireSqlitePathFailure(snapshot, "SQLite VACUUM INTO", tooDeep.resolve(".db-"), database, blockedBackup);
        try (var files = Files.list(tooDeep)) {
            require(files.findAny().isEmpty(), "native stage failure left no backup, stage or sidecars");
        }

        Path blockedSource = Files.copy(backup, tooDeep.resolve("source.db"));
        Path missingBackup = nearBoundary.resolve("missing.db");
        requireSqlitePathFailure(snapshot, "open SQLite source", blockedSource, blockedSource, missingBackup);
        requireSqlitePathFailure(verify, "open immutable SQLite backup", blockedSource, blockedSource);
        try (var files = Files.list(nearBoundary)) {
            require(files.toList().equals(List.of(backup)), "native source failure removed the stage");
        }
    }

    private static Path windowsDirectory(Path root, int length) throws IOException {
        return Files.createDirectories(root.resolve("x".repeat(length - root.toString().length() - 1)));
    }

    private static void callSnapshotMethod(Method method, Path... paths) throws Exception {
        try {
            method.invoke(null, (Object[]) paths);
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof IOException failure) {
                throw failure;
            }
            throw exception;
        }
    }

    private static void requireSqlitePathFailure(Method method, String phase, Path path, Path... paths)
            throws Exception {
        try {
            callSnapshotMethod(method, paths);
            throw new AssertionError("Expected native SQLite failure during " + phase + " at " + path);
        } catch (IOException expected) {
            require(expected.getCause() instanceof SQLException && expected.getMessage().contains(phase)
                            && expected.getMessage().contains(path.toString()),
                    "expected SQLite phase and path in failure, got " + expected);
        }
    }

    private void checkSchedule(BackupManager manager, LocalDate date) throws ReflectiveOperationException {
        scheduledBackup.invoke(manager, date, 2, 1);
    }

    private void upgradeBackup(Connection writer, BackupManager manager) throws Exception {
        String backupName = "respawn-points-v" + plugin.getPluginMeta().getVersion();
        Path versionBackup = backups.resolve(backupName + ".db");
        Path state = backups.resolve("backup-state.yml");
        Path sidecar = Files.writeString(versionBackup.resolveSibling(versionBackup.getFileName() + "-wal"), "blocker");
        try {
            manager.requirePreUpgradeDatabaseBackup();
            throw new AssertionError("required backup succeeded with a blocked destination");
        } catch (IOException expected) {
            require(Files.notExists(versionBackup) && Files.readString(state).contains("last-plugin-version: older"),
                    "failed pre-upgrade backup did not publish or advance the version");
        } finally {
            Files.delete(sidecar);
        }

        manager.requirePreUpgradeDatabaseBackup();
        require(rows(versionBackup).size() == 3, "required backup included the committed WAL before stores opened");
        manager.recordDatabaseVersion();
        var restarted = new BackupManager(plugin);
        restarted.requirePreUpgradeDatabaseBackup();
        Path nextVersionBackup = backups.resolve(backupName + "-1.db");
        require(Files.notExists(nextVersionBackup), "same-version restart used the recorded version");

        execute(writer, "INSERT INTO player_beds VALUES (4, 'committed after version change')");
        Files.writeString(state, "last-plugin-version: another-version\n");
        restarted.requirePreUpgradeDatabaseBackup();
        require(rows(nextVersionBackup).size() == 4 && rows(versionBackup).size() == 3,
                "returning to a previously backed up version takes a fresh snapshot");
    }

    private void checkAsyncSchedule() throws Exception {
        var manager = new BackupManager(plugin);
        plugin.getConfig().set(INTERVAL, 1);
        manager.configureScheduledDatabaseBackups();
        try {
            Path today = scheduled(LocalDate.now());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (Files.notExists(today) && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            require(rows(today).size() == 4, "Paper's async task published a live snapshot on its own");
        } finally {
            manager.stopScheduledDatabaseBackups();
        }
    }

    private Path scheduled(LocalDate date) {
        return backups.resolve("respawn-points-" + date + ".db");
    }

    private static Connection open(Path path) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static List<String> rows(Path path) throws SQLException {
        require(Files.isRegularFile(path), "expected a published database at " + path);
        require(Files.notExists(path.resolveSibling(path.getFileName() + "-wal")), "backup is standalone");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path.toUri().toASCIIString()
                + "?mode=ro&immutable=1");
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT name FROM player_beds ORDER BY id")) {
            List<String> values = new ArrayList<>();
            while (result.next()) {
                values.add(result.getString(1));
            }
            return values;
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
