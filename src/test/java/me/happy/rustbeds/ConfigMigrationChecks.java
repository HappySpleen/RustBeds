package me.happy.rustbeds;

import me.happy.rustbeds.utils.AtomicFileWrite;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class ConfigMigrationChecks {
    private final RustBeds plugin;
    private final Path directory;
    private final Path config;
    private final Path backups;
    private final Method merge;
    private final int supportedVersion;

    private ConfigMigrationChecks(RustBeds plugin, Path directory) throws Exception {
        this.plugin = plugin;
        this.directory = directory;
        config = directory.resolve("config.yml");
        backups = directory.resolve("backups/config");
        merge = RustBeds.class.getDeclaredMethod("mergeConfigWithTemplate", File.class);
        merge.setAccessible(true);
        try (var reader = new InputStreamReader(plugin.getResource("config.yml"), StandardCharsets.UTF_8)) {
            YamlConfiguration template = new YamlConfiguration();
            template.load(reader);
            supportedVersion = template.getInt("config-version");
        }
    }

    static void run(RustBeds plugin) throws Exception {
        File dataFolder = plugin.getDataFolder();
        Path fixture = Files.createTempDirectory(dataFolder.toPath(), "config-migration-");
        var field = JavaPlugin.class.getDeclaredField("dataFolder");
        field.setAccessible(true);
        field.set(plugin, fixture.toFile());
        try {
            var checks = new ConfigMigrationChecks(plugin, fixture);
            checks.unwritableBackup();
            checks.interruptedWrite();
            checks.forwardMigration();
            checks.attemptedDowngrade();
        } finally {
            field.set(plugin, dataFolder);
        }
    }

    private void unwritableBackup() throws Exception {
        Files.createDirectories(backups.getParent());
        Files.writeString(backups, "A file prevents this directory from being created.");
        try {
            for (boolean fresh : new boolean[] { false, true }) {
                String previous = fixture("4", fresh);
                Files.writeString(config, previous);
                expectMergeFailure("backup");
                require(Files.readString(config).equals(previous), "backup failure preserved the original config");
                requireNoTempFiles();
            }
            Files.writeString(config, fixture("4", false).replace("    fresh-on-version-change:",
                    "    backup-before-update: false\n    fresh-on-version-change:"));
            mergeConfig();
            require(readConfig().getInt("config-version") == supportedVersion,
                    "explicit backup opt-out permits forward migration");
            require(!readConfig().getBoolean("backups.config.backup-before-update"),
                    "forward merge preserves explicit backup opt-out");
            require(Files.isRegularFile(backups), "opt-out made no writes at the blocked backup location");
        } finally {
            Files.delete(backups);
        }
    }

    private void interruptedWrite() throws Exception {
        String previous = fixture("4", true);
        Files.writeString(config, previous);
        try {
            AtomicFileWrite.replace(config, staged -> {
                require(staged.getParent().equals(config.toAbsolutePath().getParent()), "stage is beside live config");
                Files.writeString(staged, "config-version: [");
                throw new InterruptedIOException("injected interruption after partial write");
            });
            throw new AssertionError("partial staged write was reported as successful");
        } catch (InterruptedIOException expected) {
            require(Files.readString(config).equals(previous), "partial staged write left the live config intact");
            requireNoTempFiles();
        }

        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")) {
            Class<?> extendedOptions = Class.forName("com.sun.nio.file.ExtendedOpenOption");
            OpenOption denyDelete = (OpenOption) extendedOptions.getField("NOSHARE_DELETE").get(null);
            try (FileChannel held = FileChannel.open(config, StandardOpenOption.READ, denyDelete)) {
                expectMergeFailure(null);
                require(Files.readString(config).equals(previous), "failed atomic replacement preserved the live file");
                require(backupFiles().size() == 1 && Files.readString(backupFiles().getFirst()).equals(previous),
                        "failed publication still left a usable backup");
                requireNoTempFiles();
            }
        }
    }

    private void forwardMigration() throws Exception {
        String previous = fixture("4", false).replace("\n", "\r\n");
        Files.writeString(config, previous);
        int backupCount = backupFiles().size();
        mergeConfig();
        YamlConfiguration migrated = readConfig();
        require(migrated.getInt("config-version") == supportedVersion && migrated.getInt("max-beds") == 7,
                "normal forward migration commits and keeps configured values");
        require("España".equals(migrated.getString("custom.description")), "forward migration kept custom UTF-8 data");
        require(migrated.getDouble("safe-location-search.vertical-radius-blocks") == 0.5
                        && migrated.getDouble("safe-location-search.required-space-height-blocks") == 1.8,
                "known historical defaults migrate to the new schema");
        require(backupFiles().size() == backupCount + 1 && hasBackup(previous),
                "forward migration published a byte-for-byte backup of the old config");
        requireNoTempFiles();

        String freshPrevious = fixture("4", true);
        Files.writeString(config, freshPrevious);
        mergeConfig();
        require(readConfig().getInt("config-version") == supportedVersion
                        && !readConfig().contains("custom.description") && hasBackup(freshPrevious),
                "explicit forward reset published bundled defaults with a backup");
        requireNoTempFiles();
    }

    private void attemptedDowngrade() throws Exception {
        int backupCount = backupFiles().size();
        for (String version : List.of(Integer.toString(supportedVersion + 1), "2147483648",
                "9223372036854775808")) {
            String newer = fixture(version, true)
                    .replace("required-space-height-blocks: 1.625", "required-space-height-blocks: 1.8")
                    .replace("\n", "\r\n");
            Files.writeString(config, newer);
            mergeConfig();
            require(Files.readString(config).equals(newer), "downgrade preserved the newer config byte-for-byte");
        }
        String invalid = fixture(Integer.toString(supportedVersion + 1), true);
        Files.writeString(config, invalid);
        expectMergeFailure("safe-location-search.required-space-height-blocks");
        require(Files.readString(config).equals(invalid), "invalid newer settings were preserved for repair");
        require(backupFiles().size() == backupCount, "attempted downgrade made no config backup for an unchanged file");
        requireNoTempFiles();
    }

    private void mergeConfig() throws Exception {
        try {
            merge.invoke(plugin, config.toFile());
        } catch (InvocationTargetException exception) {
            if (exception.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw exception;
        }
    }

    private void expectMergeFailure(String detail) throws Exception {
        try {
            mergeConfig();
        } catch (IOException expected) {
            require(detail == null || expected.getMessage().contains(detail), "expected failure during " + detail);
            return;
        }
        throw new AssertionError("the attempted config replacement succeeded");
    }

    private YamlConfiguration readConfig() throws Exception {
        var yaml = new YamlConfiguration();
        yaml.load(config.toFile());
        return yaml;
    }

    private List<Path> backupFiles() throws IOException {
        if (!Files.isDirectory(backups)) {
            return List.of();
        }
        try (var files = Files.list(backups)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".yml")).toList();
        }
    }

    private boolean hasBackup(String previous) throws IOException {
        for (Path file : backupFiles()) {
            if (Files.readString(file).equals(previous)) {
                return true;
            }
        }
        return false;
    }

    private void requireNoTempFiles() throws IOException {
        try (var files = Files.list(directory)) {
            require(files.noneMatch(path -> path.getFileName().toString().startsWith(".config.yml-")),
                    "config staging files cleaned up");
        }
    }

    private static String fixture(String version, boolean fresh) {
        return """
                # Operator's original configuration.
                config-version: %s
                max-beds: 7
                backups:
                  config:
                    fresh-on-version-change: %s
                safe-location-search:
                  vertical-radius-blocks: 0.375
                  required-space-height-blocks: 1.625
                custom:
                  description: España
                """.formatted(version, fresh);
    }
}
