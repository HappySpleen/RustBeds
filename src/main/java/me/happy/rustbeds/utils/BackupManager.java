package me.happy.rustbeds.utils;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import me.happy.rustbeds.RustBeds;
import org.bukkit.ChatColor;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class BackupManager {
    private static final String DATABASE_FILE_NAME = "respawn-points.db";
    private static final String CONFIG_BACKUP_FOLDER = "config";
    private static final String DATABASE_BACKUP_FOLDER = "DB";
    private static final String BACKUP_STATE_FILE_NAME = "backup-state.yml";
    private static final String DATABASE_BACKUP_BEFORE_UPDATE_PATH = "backups.database.backup-before-update";
    private static final String DATABASE_BACKUP_INTERVAL_DAYS_PATH = "backups.database.backup-interval-days";
    private static final String DATABASE_MAX_SCHEDULED_BACKUPS_PATH = "backups.database.max-scheduled-backups";
    private static final String LAST_PLUGIN_VERSION_KEY = "last-plugin-version";
    private static final List<String> SQLITE_SIDECARS = List.of("-wal", "-shm", "-journal");
    private static final DateTimeFormatter CONFIG_BACKUP_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Pattern SCHEDULED_DATABASE_BACKUP_PATTERN =
            Pattern.compile("^respawn-points-(\\d{4}-\\d{2}-\\d{2})\\.db$");

    private final RustBeds plugin;
    private final Path databaseFile;
    private final Path databaseBackupFolder;

    private ScheduledTask scheduledTask;
    private volatile BackupSchedule schedule;
    private LocalDate lastScheduleScan;
    private LocalDate lastVerifiedDate;

    public BackupManager(RustBeds plugin) {
        this.plugin = plugin;
        Path dataFolder = plugin.getDataFolder().toPath();
        databaseFile = dataFolder.resolve(DATABASE_FILE_NAME);
        databaseBackupFolder = dataFolder.resolve("backups").resolve(DATABASE_BACKUP_FOLDER);
    }

    public boolean backupConfigBeforeVersionUpdate(File configFile, String sourceConfigVersion,
            int targetConfigVersion) {
        if (configFile == null) {
            return false;
        }
        try {
            return backupConfigBeforeVersionUpdate(sourceConfigVersion, targetConfigVersion,
                    Files.readAllBytes(configFile.toPath()));
        } catch (IOException | SecurityException exception) {
            plugin.getLogger().warning("Could not read config.yml for backup: " + exception.getMessage());
            return false;
        }
    }

    public boolean backupConfigBeforeVersionUpdate(String sourceConfigVersion, int targetConfigVersion,
            byte[] previousConfig) {
        String backupName = "config-v" + sanitizeNamePart(sourceConfigVersion)
                + "-to-v" + targetConfigVersion
                + "-" + LocalDateTime.now().format(CONFIG_BACKUP_TIMESTAMP)
                + ".yml";
        try {
            Path folder = Files.createDirectories(configBackupFolder());
            Path backup = folder.resolve(backupName);
            if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
                backup = uniqueBackupFile(folder, backupName);
            }
            AtomicFileWrite.replace(backup, staged -> {
                AtomicFileWrite.writeAndSync(staged, previousConfig);
                verifyConfigBackup(staged, previousConfig);
            });
            verifyConfigBackup(backup, previousConfig);
            plugin.getLogger().info("Backed up config.yml before replacing it.");
            logBackupLocation("Config backup", backup);
            return true;
        } catch (IOException | SecurityException exception) {
            plugin.getLogger().warning("Could not create a usable config.yml backup: " + exception.getMessage());
            return false;
        }
    }

    private static void verifyConfigBackup(Path backup, byte[] previousConfig) throws IOException {
        if (!Files.isRegularFile(backup) || !Arrays.equals(previousConfig, Files.readAllBytes(backup))) {
            throw new IOException("Config backup could not be verified at " + backup);
        }
    }

    public void requirePreUpgradeDatabaseBackup() throws IOException {
        String version = pluginVersion();
        if (!plugin.getConfig().getBoolean(DATABASE_BACKUP_BEFORE_UPDATE_PATH, true)
                || Files.notExists(databaseFile)
                || Objects.equals(loadBackupState().getString(LAST_PLUGIN_VERSION_KEY), version)) {
            return;
        }

        Files.createDirectories(databaseBackupFolder);
        String backupName = "respawn-points-v" + sanitizeNamePart(version) + ".db";
        // A server can return to the same version after running another version and changing data.
        Path backup = uniqueBackupFile(databaseBackupFolder, backupName);
        writeDatabaseSnapshot(databaseFile, backup);
        plugin.getLogger().info("Backed up respawn-points.db before opening it with RustBeds " + version + ".");
        logBackupLocation("Database update backup", backup);
    }

    public void recordDatabaseVersion() {
        String version = pluginVersion();
        YamlConfiguration state = loadBackupState();
        if (Objects.equals(state.getString(LAST_PLUGIN_VERSION_KEY), version)) {
            return;
        }
        state.set(LAST_PLUGIN_VERSION_KEY, version);
        try {
            Files.createDirectories(databaseBackupFolder);
            AtomicFileWrite.replace(backupStateFile(), staged ->
                    AtomicFileWrite.writeAndSync(staged, state.saveToString().getBytes(StandardCharsets.UTF_8)));
        } catch (IOException | SecurityException exception) {
            plugin.getLogger().warning("Could not save database backup state: " + exception.getMessage());
        }
    }

    public void importLegacyDatabase(Path source) throws IOException {
        writeDatabaseSnapshot(source, databaseFile);
    }

    public void configureScheduledDatabaseBackups() {
        int intervalDays = plugin.getConfig().getInt(DATABASE_BACKUP_INTERVAL_DAYS_PATH, 0);
        if (intervalDays <= 0) {
            stopScheduledDatabaseBackups();
            return;
        }
        int retention = Math.max(1, plugin.getConfig().getInt(DATABASE_MAX_SCHEDULED_BACKUPS_PATH, 7));
        schedule = new BackupSchedule(intervalDays, retention);
        if (scheduledTask == null) {
            scheduledTask = plugin.getServer().getAsyncScheduler().runAtFixedRate(plugin, task -> {
                BackupSchedule active = schedule;
                if (active != null && !task.isCancelled()) {
                    runScheduledDatabaseBackup(LocalDate.now(), active.intervalDays(), active.retention());
                }
            }, 1, 60, TimeUnit.SECONDS);
        }
    }

    public void stopScheduledDatabaseBackups() {
        schedule = null;
        if (scheduledTask != null) {
            scheduledTask.cancel();
            scheduledTask = null;
        }
    }

    private synchronized void runScheduledDatabaseBackup(LocalDate today, int intervalDays, int retention) {
        if (Files.notExists(databaseFile)) {
            return;
        }
        try {
            if (!today.equals(lastScheduleScan)) {
                lastVerifiedDate = scheduledBackups(today).stream()
                        .filter(backup -> isVerifiedBackup(backup.path()))
                        .map(ScheduledDatabaseBackup::backupDate)
                        .findFirst().orElse(null);
                lastScheduleScan = today;
                if (today.equals(lastVerifiedDate)) {
                    pruneScheduledDatabaseBackups(today, retention);
                }
            }
            if (lastVerifiedDate != null && today.isBefore(lastVerifiedDate.plusDays(intervalDays))) {
                return;
            }

            Files.createDirectories(databaseBackupFolder);
            Path backup = databaseBackupFolder.resolve("respawn-points-" + today + ".db");
            if (!Files.exists(backup, LinkOption.NOFOLLOW_LINKS) || !isVerifiedBackup(backup)) {
                writeDatabaseSnapshot(databaseFile, backup);
                plugin.getLogger().info("Created scheduled respawn-points.db backup for " + today + ".");
                logBackupLocation("Scheduled database backup", backup);
            }
            lastVerifiedDate = today;
            pruneScheduledDatabaseBackups(today, retention);
        } catch (IOException | UncheckedIOException | SecurityException exception) {
            plugin.getLogger().warning("Could not complete scheduled database backup: " + exception.getMessage());
        }
    }

    private void pruneScheduledDatabaseBackups(LocalDate replacementDate, int retention) throws IOException {
        int kept = 1;
        for (ScheduledDatabaseBackup backup : scheduledBackups(replacementDate.minusDays(1))) {
            if (!isVerifiedBackup(backup.path())) {
                continue;
            }
            if (kept < retention) {
                kept++;
                continue;
            }
            try {
                Files.deleteIfExists(backup.path());
            } catch (IOException | SecurityException exception) {
                plugin.getLogger().warning("Could not delete old database backup "
                        + backup.path().getFileName() + ": " + exception.getMessage());
            }
        }
    }

    private List<ScheduledDatabaseBackup> scheduledBackups(LocalDate throughDate) throws IOException {
        if (Files.notExists(databaseBackupFolder)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.list(databaseBackupFolder)) {
            return paths
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .map(this::scheduledDatabaseBackup)
                    .flatMap(Optional::stream)
                    .filter(backup -> !backup.backupDate().isAfter(throughDate))
                    .sorted(Comparator.comparing(ScheduledDatabaseBackup::backupDate).reversed())
                    .toList();
        }
    }

    private Optional<ScheduledDatabaseBackup> scheduledDatabaseBackup(Path path) {
        Matcher matcher = SCHEDULED_DATABASE_BACKUP_PATTERN.matcher(path.getFileName().toString());
        if (!matcher.matches()) {
            return Optional.empty();
        }

        return readBackupDate(matcher.group(1))
                .map(backupDate -> new ScheduledDatabaseBackup(path, backupDate));
    }

    private Optional<LocalDate> readBackupDate(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }

        try {
            return Optional.of(LocalDate.parse(value));
        } catch (DateTimeParseException ignored) {
            return Optional.empty();
        }
    }

    private boolean isVerifiedBackup(Path backup) {
        try {
            verifyDatabaseSnapshot(backup);
            return true;
        } catch (IOException | SecurityException exception) {
            plugin.getLogger().warning("Cannot use database backup " + backup.getFileName() + ": " + exception.getMessage());
            return false;
        }
    }

    private static void writeDatabaseSnapshot(Path source, Path backup) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw new IOException("Database source is not a regular file at " + source);
        }
        requireNoSidecars(backup);
        // SQLite also needs room for a journal suffix when opening the stage.
        AtomicFileWrite.replace(backup, ".db-", staged -> {
            // Let SQLite read a consistent view of the source, including committed WAL pages.
            try (Connection database = openDatabase(source, "mode=rw", "Could not open SQLite source")) {
                try (var snapshot = database.prepareStatement("VACUUM INTO ?")) {
                    snapshot.setString(1, sqliteFileUri(staged));
                    snapshot.execute();
                } catch (SQLException exception) {
                    throw sqliteFailure("SQLite VACUUM INTO failed for stage", staged, exception);
                }
            } catch (SQLException exception) {
                throw sqliteFailure("Could not close SQLite source", source, exception);
            }

            verifyDatabaseSnapshot(staged);
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
        });
    }

    private static void verifyDatabaseSnapshot(Path backup) throws IOException {
        if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular SQLite backup file");
        }
        requireNoSidecars(backup);
        try (var input = Files.newInputStream(backup)) {
            byte[] header = input.readNBytes(100);
            // WAL-mode main files can appear readable even if the copy omitted committed pages.
            if (header.length != 100 || header[18] != 1 || header[19] != 1) {
                throw new IOException("Expected a complete SQLite file in rollback journal format");
            }
        }
        try (Connection database = openDatabase(backup, "mode=ro&immutable=1", "Could not open immutable SQLite backup");
             var statement = database.createStatement();
             var result = statement.executeQuery("PRAGMA integrity_check")) {
            if (!result.next()) {
                throw new IOException("SQLite integrity check returned no result");
            }
            String status = result.getString(1);
            if (!"ok".equals(status) || result.next()) {
                throw new IOException("SQLite integrity check failed: " + status);
            }
        } catch (SQLException exception) {
            throw sqliteFailure("Could not run SQLite integrity check on backup", backup, exception);
        }
    }

    private static void requireNoSidecars(Path backup) throws IOException {
        for (String suffix : SQLITE_SIDECARS) {
            Path sidecar = backup.resolveSibling(backup.getFileName() + suffix);
            if (!Files.notExists(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Backup has an SQLite sidecar at " + sidecar);
            }
        }
    }

    private static Connection openDatabase(Path file, String options, String phase) throws IOException {
        try {
            return DriverManager.getConnection("jdbc:sqlite:" + sqliteFileUri(file) + "?" + options);
        } catch (SQLException exception) {
            throw sqliteFailure(phase, file, exception);
        }
    }

    private static String sqliteFileUri(Path file) {
        return file.toUri().toASCIIString();
    }

    private static IOException sqliteFailure(String phase, Path file, SQLException exception) {
        return new IOException(phase + " at " + file.toAbsolutePath() + ": " + exception.getMessage(), exception);
    }

    private void logBackupLocation(String label, Path backupFile) {
        if (backupFile == null) {
            return;
        }

        plugin.getServer().getConsoleSender().sendMessage(ChatColor.YELLOW
                + "[RustBeds] " + label + " location: " + backupFile.toAbsolutePath());
    }

    private Path uniqueBackupFile(Path backupFolder, String backupFileName) {
        int extensionIndex = backupFileName.lastIndexOf('.');
        String baseName = extensionIndex >= 0 ? backupFileName.substring(0, extensionIndex) : backupFileName;
        String extension = extensionIndex >= 0 ? backupFileName.substring(extensionIndex) : "";

        int counter = 1;
        Path candidate = backupFolder.resolve(backupFileName);
        while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            candidate = backupFolder.resolve(baseName + "-" + counter + extension);
            counter++;
        }
        return candidate;
    }

    private YamlConfiguration loadBackupState() {
        File stateFile = backupStateFile().toFile();
        if (!stateFile.isFile()) {
            return new YamlConfiguration();
        }

        return YamlConfiguration.loadConfiguration(stateFile);
    }

    private Path configBackupFolder() {
        return plugin.getDataFolder().toPath().resolve("backups").resolve(CONFIG_BACKUP_FOLDER);
    }

    private Path backupStateFile() {
        return databaseBackupFolder.resolve(BACKUP_STATE_FILE_NAME);
    }

    private String pluginVersion() {
        String version = plugin.getPluginMeta().getVersion();
        if (version == null || version.isBlank()) {
            return "unknown";
        }
        return version;
    }

    private String sanitizeNamePart(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private record ScheduledDatabaseBackup(Path path, LocalDate backupDate) {
    }

    private record BackupSchedule(int intervalDays, int retention) {
    }
}
