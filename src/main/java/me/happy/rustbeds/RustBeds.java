package me.happy.rustbeds;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import me.happy.rustbeds.commands.RespawnMenuCommand;
import me.happy.rustbeds.gui.BedrockMenus;
import me.happy.rustbeds.gui.MenuHeads;
import me.happy.rustbeds.listeners.*;
import me.happy.rustbeds.metrics.MetricsBootstrap;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.AtomicFileWrite;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.BackupManager;
import me.happy.rustbeds.utils.BedBlockStore;
import me.happy.rustbeds.utils.StrawBeds;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.RespawnAnchorStore;
import me.happy.rustbeds.utils.RespawnSafetyUtils;
import me.happy.rustbeds.utils.UpdateChecker;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.Permissible;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.stream.Stream;

public final class RustBeds extends JavaPlugin {
    private static final int CURRENT_CONFIG_VERSION = 12;
    private static final String CONFIG_FILE_NAME = "config.yml";
    private static final String DEFAULT_LANGUAGE = "enUS";
    private static final String LEGACY_PLUGIN_FOLDER_NAME = "MultipleBedSpawn";
    private static final String DATABASE_FILE_NAME = "respawn-points.db";
    private static final String FRESH_CONFIG_ON_VERSION_CHANGE_PATH = "backups.config.fresh-on-version-change";
    private static final String CONFIG_BACKUP_BEFORE_UPDATE_PATH = "backups.config.backup-before-update";
    private static final String SAFE_LOCATION_VERTICAL_RADIUS_PATH = "safe-location-search.vertical-radius-blocks";
    private static final String SAFE_LOCATION_REQUIRED_SPACE_HEIGHT_PATH =
            "safe-location-search.required-space-height-blocks";
    private static final double OLD_DEFAULT_SAFE_LOCATION_VERTICAL_RADIUS = 0.375D;
    private static final double OLD_DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT = 1.625D;
    private static final double DEFAULT_SAFE_LOCATION_VERTICAL_RADIUS = 0.5D;
    private static final double DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT = 1.8D;
    private static final double CONFIG_DOUBLE_EPSILON = 0.0000001D;
    private static final List<String> LEGACY_DATA_FILES = List.of(
            CONFIG_FILE_NAME,
            DATABASE_FILE_NAME,
            "bed-ownership.yml",
            "respawn-anchor-registry.yml"
    );
    private static final Set<String> REMOVED_CONFIG_PATHS = Set.of(
            "disable-sleeping",
            "remove-beds-gui",
            "audit-log.verbose"
    );

    public static final String ADMIN_PERMISSION = "rustbeds.admin";
    public static final String LEGACY_ADMIN_PERMISSION = "multiplebedspawn.admin";
    public static final String SKIP_COOLDOWN_PERMISSION = "rustbeds.skipcooldown";
    public static final String LEGACY_SKIP_COOLDOWN_PERMISSION = "multiplebedspawn.skipcooldown";
    public static final String MAXCOUNT_PERMISSION_PREFIX = "rustbeds.maxcount.";
    public static final String LEGACY_MAXCOUNT_PERMISSION_PREFIX = "multiplebedspawn.maxcount.";

    private volatile RuntimeSettings settings;
    private BackupManager backupManager;
    private PlayerBedStore playerBedStore;
    private BedBlockStore bedBlockStore;
    private RespawnAnchorStore respawnAnchorStore;
    private UpdateChecker updateChecker;
    private MenuHeads menuHeads;
    private BedrockMenus bedrockMenus;
    private StrawBeds strawBeds;

    private static RustBeds instance;

    @Override
    public void onEnable() {
        instance = this;
        menuHeads = new MenuHeads(this);

        backupManager = new BackupManager(this);
        migrateLegacyDataFolder();
        try {
            settings = initializeConfig();
        } catch (IOException | SecurityException exception) {
            throw new IllegalStateException("Could not activate RustBeds settings. " + exception.getMessage(), exception);
        }
        try {
            backupManager.requirePreUpgradeDatabaseBackup();
        } catch (IOException | SecurityException exception) {
            throw new IllegalStateException("Required pre-upgrade database backup failed. RustBeds will not open "
                    + "or migrate its database. " + exception.getMessage(), exception);
        }
        try {
            bedBlockStore = new BedBlockStore(getDataFolder());
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not open the RustBeds bed registry", exception);
        }
        getServer().getPluginManager().registerEvents(new LegacyBedMigrationListener(bedBlockStore), this);
        playerBedStore = new PlayerBedStore(this);
        try {
            playerBedStore.applyStrawBedMode(getConfig());
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not load Straw Bed usage", exception);
        }
        respawnAnchorStore = new RespawnAnchorStore(this);
        backupManager.recordDatabaseVersion();
        backupManager.configureScheduledDatabaseBackups();
        MetricsBootstrap.start(this);
        AuditLog.initialize(this);
        updateChecker = new UpdateChecker(this);
        bedrockMenus = new BedrockMenus(this);

        getServer().getPluginManager().registerEvents(new PlayerRespawnListener(this), this);
        getServer().getPluginManager().registerEvents(new RespawnMenuHandler(this), this);
        getServer().getPluginManager().registerEvents(new BedMenuInputListener(this), this);
        getServer().getPluginManager().registerEvents(new AdminBedsMenuHandler(this), this);
        var destructionListener = new BedDestroyedListener(this);
        getServer().getPluginManager().registerEvents(destructionListener, this);
        getServer().getScheduler().runTaskTimer(this, destructionListener::retryDestroyedPoints, 1L, 20L);
        strawBeds = new StrawBeds(this, destructionListener);
        getServer().getPluginManager().registerEvents(new PlayerGetsOnBedListener(this), this);
        getServer().getPluginManager().registerEvents(strawBeds, this);
        getServer().getPluginManager().registerEvents(new RespawnAnchorListener(this), this);
        getServer().getPluginManager().registerEvents(new PlayerSetSpawnListener(this), this);
        getServer().getPluginManager().registerEvents(new PlayerJoinListener(this), this);
        getServer().getPluginManager().registerEvents(updateChecker, this);

        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands commands = event.registrar();
            commands.register(RespawnMenuCommand.LABEL, RespawnMenuCommand.DESCRIPTION, List.of(),
                    new RespawnMenuCommand(this));
        });

        this.getLogger().info("Commands registered with Paper lifecycle manager");
        updateChecker.checkForUpdates();
    }

    public static RustBeds getInstance() {
        return instance;
    }

    public MenuHeads getMenuHeads() {
        return menuHeads;
    }

    public BedrockMenus getBedrockMenus() {
        return bedrockMenus;
    }

    public StrawBeds getStrawBeds() {
        return strawBeds;
    }

    public PlayerBedStore getPlayerBedStore() {
        return playerBedStore;
    }

    public RespawnAnchorStore getRespawnAnchorStore() {
        return respawnAnchorStore;
    }

    public BedBlockStore getBedBlockStore() {
        return bedBlockStore;
    }

    public String getPluginFileName() {
        return getFile().getName();
    }

    @Override
    public FileConfiguration getConfig() {
        RuntimeSettings active = settings;
        if (active == null) {
            throw new IllegalStateException("RustBeds settings have not been activated");
        }
        return active.config();
    }

    public String getMessages(String path) {
        RuntimeSettings active = settings;
        return active == null ? null : active.messages().get(path);
    }

    public String message(String path, String fallback) {
        String value = getMessages(path);
        if (value == null) {
            value = fallback;
        }
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    public String registrationSuccessMessage(BedData.RespawnPointType respawnPointType) {
        if (respawnPointType == BedData.RespawnPointType.ANCHOR) {
            return message("anchor-registered-successfully-message", "Respawn Anchor Registered Successfully");
        }
        if (respawnPointType == BedData.RespawnPointType.STRAW_BED) {
            return message("straw-bed-registered-successfully-message", "Straw Bed registered successfully.");
        }

        return message("bed-registered-successfully-message", "Bed Registered Successfully");
    }

    public String renameSuccessMessage(BedData.RespawnPointType respawnPointType) {
        if (respawnPointType == BedData.RespawnPointType.ANCHOR) {
            return message("anchor-name-change-success-message", "Respawn Anchor name change successful!");
        }

        return message("bed-name-change-success-message", "Bed name change successful!");
    }

    public boolean isWorldEnabled(String worldName) {
        String name = worldName.toLowerCase(Locale.ROOT);
        List<String> denylist = getConfig().getStringList("denylist");
        List<String> allowlist = getConfig().getStringList("allowlist");
        return denylist.stream().noneMatch(world -> name.equals(world.toLowerCase(Locale.ROOT)))
                && (allowlist.isEmpty() || allowlist.stream().anyMatch(world -> name.equals(world.toLowerCase(Locale.ROOT))));
    }

    public long getOfflineRespawnPointDestroyedMessageDelayTicks() {
        return Math.max(0L, getConfig().getLong("offline-respawn-point-destroyed-message-delay-ticks", 100L));
    }

    public long getShareInviteExpirySeconds() {
        return Math.max(1L, getConfig().getLong("share-invite-expiry-seconds", 300L));
    }

    public boolean usesTransferSharingLanguage() {
        return getConfig().getBoolean("exclusive-bed");
    }

    public String sharingModeMessage(String shareKey, String shareFallback, String transferKey,
            String transferFallback) {
        return sharingModeMessage(usesTransferSharingLanguage(), shareKey, shareFallback, transferKey,
                transferFallback);
    }

    public String sharingModeMessage(boolean transfer, String shareKey, String shareFallback, String transferKey,
            String transferFallback) {
        return transfer
                ? message(transferKey, transferFallback)
                : message(shareKey, shareFallback);
    }

    public int getSafeLocationHorizontalRadiusBlocks() {
        double radius = getConfig().getDouble("safe-location-search.horizontal-radius-blocks", 2);
        return Double.isFinite(radius) ? RespawnSafetyUtils.boundedHorizontalRadius((int) radius) : 2;
    }

    public double getSafeLocationVerticalRadiusBlocks() {
        return RespawnSafetyUtils.boundedVerticalRadius(getConfig().getDouble(SAFE_LOCATION_VERTICAL_RADIUS_PATH,
                DEFAULT_SAFE_LOCATION_VERTICAL_RADIUS));
    }

    public double getSafeLocationRequiredSpaceHeightBlocks() {
        return RespawnSafetyUtils.boundedClearance(getConfig().getDouble(SAFE_LOCATION_REQUIRED_SPACE_HEIGHT_PATH,
                DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT));
    }

    public boolean hasAdminPermission(CommandSender sender) {
        return sender.hasPermission(ADMIN_PERMISSION)
                || (!sender.isPermissionSet(ADMIN_PERMISSION) && sender.hasPermission(LEGACY_ADMIN_PERMISSION));
    }

    public boolean hasSkipCooldownPermission(Permissible permissible) {
        return permissible.hasPermission(SKIP_COOLDOWN_PERMISSION)
                || permissible.hasPermission(LEGACY_SKIP_COOLDOWN_PERMISSION);
    }

    @Override
    public void reloadConfig() {
        try {
            reloadPluginSettings();
        } catch (IOException exception) {
            throw new IllegalStateException(exception.getMessage(), exception);
        }
    }

    public void reloadPluginSettings() throws IOException {
        RuntimeSettings previous = settings;
        if (previous == null) {
            throw new IOException("RustBeds has no active settings. Check the startup error in the server log");
        }
        RuntimeSettings candidate;
        try {
            candidate = initializeConfig();
        } catch (SecurityException exception) {
            throw new IOException("Could not access config.yml. Check the server file permissions", exception);
        }
        if (strawBeds.blocksModeChange(candidate.config())) {
            throw new IOException("Wait for active Straw Bed sleeps and respawns to finish, then reload again to change the usage mode.");
        }
        try {
            playerBedStore.reload();
            respawnAnchorStore.reload();
        } catch (RuntimeException exception) {
            throw new IOException("Could not reload the SQLite stores. Check respawn-points.db and the server log", exception);
        }

        settings = candidate;
        try {
            refreshSettingsServices();
            playerBedStore.applyStrawBedMode(candidate.config());
        } catch (SQLException | RuntimeException exception) {
            settings = previous;
            try {
                refreshSettingsServices();
            } catch (RuntimeException restoreFailure) {
                exception.addSuppressed(restoreFailure);
            }
            throw new IOException("Could not apply the settings to RustBeds services. See the server log", exception);
        }
        strawBeds.reloadCleanup();
        if (!previous.config().getStringList("allowlist").equals(candidate.config().getStringList("allowlist"))
                || !previous.config().getStringList("denylist").equals(candidate.config().getStringList("denylist"))
                || previous.config().getBoolean("link-worlds") != candidate.config().getBoolean("link-worlds")
                || !previous.config().getString("straw-beds.usage-mode")
                        .equalsIgnoreCase(candidate.config().getString("straw-beds.usage-mode"))) {
            RespawnMenuHandler.refreshWorldPolicyViews();
        }
    }

    private void refreshSettingsServices() {
        backupManager.configureScheduledDatabaseBackups();
        if (updateChecker != null) {
            updateChecker.reload();
        }
        if (strawBeds != null) {
            strawBeds.refreshProtection();
        }
        AuditLog.initialize(this);
    }

    @Override
    public void onDisable() {
        if (backupManager != null) {
            backupManager.stopScheduledDatabaseBackups();
        }
        RespawnMenuHandler.shutdown();
        AuditLog.shutdown();
        if (updateChecker != null) {
            updateChecker.shutdown();
        }
        if (strawBeds != null) {
            strawBeds.close();
        }
        if (playerBedStore != null) {
            playerBedStore.close();
        }
        if (respawnAnchorStore != null) {
            respawnAnchorStore.close();
        }
        if (bedBlockStore != null) {
            try {
                bedBlockStore.close();
            } catch (SQLException exception) {
                getLogger().log(Level.WARNING, "Could not close the RustBeds bed registry", exception);
            }
        }
    }

    private RuntimeSettings validateRuntimeSettings(YamlConfiguration config) throws IOException {
        RuntimeConfigValidation.validateBounds(config);
        if (!(config.get("lang") instanceof String lang) || !lang.matches("[A-Za-z]{4}")) {
            throw new IOException("lang in config.yml must be a bundled language code such as enUS");
        }
        Map<String, String> selected = loadLanguage(lang);
        if (DEFAULT_LANGUAGE.equals(lang)) {
            return new RuntimeSettings(config, Map.copyOf(selected));
        }
        Map<String, String> messages = loadLanguage(DEFAULT_LANGUAGE);
        messages.putAll(selected);
        return new RuntimeSettings(config, Map.copyOf(messages));
    }

    private Map<String, String> loadLanguage(String language) throws IOException {
        String resource = "languages/" + language + ".yml";
        try (InputStream input = getResource(resource)) {
            if (input == null) {
                throw new IOException("RustBeds selected an unavailable language " + language
                        + ". Check " + resource + " in the plugin JAR and lang in config.yml");
            }
            String content = decodeYaml(input.readAllBytes(), resource);
            return RuntimeConfigValidation.readLanguage(content, resource);
        }
    }

    private void migrateLegacyDataFolder() {
        File currentDataFolder = getDataFolder();
        File pluginsFolder = currentDataFolder.getParentFile();
        if (pluginsFolder == null) {
            return;
        }

        File legacyDataFolder = new File(pluginsFolder, LEGACY_PLUGIN_FOLDER_NAME);
        if (!legacyDataFolder.isDirectory()) {
            return;
        }

        if (!currentDataFolder.exists() && !currentDataFolder.mkdirs()) {
            getLogger().warning("Could not create plugin data folder at " + currentDataFolder.getAbsolutePath()
                    + " before migrating legacy data.");
            return;
        }

        for (String fileName : LEGACY_DATA_FILES) {
            migrateLegacyDataFile(legacyDataFolder, currentDataFolder, fileName);
        }

        removeLegacyFolderIfEmpty(legacyDataFolder.toPath());
    }

    private void migrateLegacyDataFile(File legacyDataFolder, File currentDataFolder, String fileName) {
        Path source = legacyDataFolder.toPath().resolve(fileName);
        if (!Files.isRegularFile(source)) {
            return;
        }

        Path target = currentDataFolder.toPath().resolve(fileName);
        if (Files.exists(target)) {
            getLogger().info("Keeping existing RustBeds " + fileName
                    + " and leaving the legacy MultipleBedSpawn copy in place.");
            return;
        }

        try {
            if (DATABASE_FILE_NAME.equals(fileName)) {
                backupManager.importLegacyDatabase(source);
                getLogger().info("Imported a verified snapshot of " + LEGACY_PLUGIN_FOLDER_NAME + "/" + fileName
                        + " and kept the legacy database in place.");
                return;
            }
            Files.move(source, target);
            getLogger().info("Migrated " + fileName + " from plugins/"
                    + LEGACY_PLUGIN_FOLDER_NAME + " to plugins/" + getDataFolder().getName() + ".");
        } catch (IOException exception) {
            if (DATABASE_FILE_NAME.equals(fileName)) {
                throw new IllegalStateException("Could not import the legacy RustBeds database at " + source, exception);
            }
            getLogger().warning("Could not migrate legacy " + fileName + " from "
                    + LEGACY_PLUGIN_FOLDER_NAME + ": " + exception.getMessage());
        }
    }

    private void removeLegacyFolderIfEmpty(Path legacyFolder) {
        try (Stream<Path> children = Files.list(legacyFolder)) {
            if (children.findAny().isPresent()) {
                return;
            }
        } catch (IOException exception) {
            getLogger().warning("Could not inspect legacy data folder " + legacyFolder + ": "
                    + exception.getMessage());
            return;
        }

        try {
            Files.deleteIfExists(legacyFolder);
        } catch (IOException exception) {
            getLogger().warning("Could not delete empty legacy data folder " + legacyFolder + ": "
                    + exception.getMessage());
        }
    }

    private RuntimeSettings initializeConfig() throws IOException {
        Path path = getDataFolder().toPath().resolve(CONFIG_FILE_NAME);
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            return mergeConfigWithTemplate(path.toFile());
        }
        if (settings != null) {
            throw new IOException("config.yml is missing. Restore it and run /beds reload again");
        }

        String content = readBundledConfigTemplate();
        RuntimeSettings candidate = validateRuntimeSettings(parseConfig(content, "bundled config.yml"));
        Files.createDirectories(path.getParent());
        AtomicFileWrite.replace(path, staged -> {
            AtomicFileWrite.writeAndSync(staged, content.getBytes(StandardCharsets.UTF_8));
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("config.yml appeared while bundled defaults were being prepared");
            }
        });
        return candidate;
    }

    private RuntimeSettings mergeConfigWithTemplate(File configFile) throws IOException {
        Path path = configFile.toPath().toRealPath();
        byte[] previous = Files.readAllBytes(path);
        String existingContent = decodeYaml(previous, CONFIG_FILE_NAME);
        String bundledContent = readBundledConfigTemplate();
        YamlConfiguration template = parseConfig(bundledContent, "bundled config.yml");
        RuntimeConfigValidation.validateTypes(RuntimeConfigValidation.readMapping(existingContent, CONFIG_FILE_NAME),
                template);
        YamlConfiguration existingConfig = parseConfig(existingContent, CONFIG_FILE_NAME);
        ConfigVersionInfo configVersionInfo = readConfigVersionInfo(existingConfig);
        if (configVersionInfo.isNewerThan(CURRENT_CONFIG_VERSION)) {
            existingConfig.setDefaults(template);
            RuntimeSettings candidate = validateRuntimeSettings(existingConfig);
            getLogger().warning("config.yml version " + configVersionInfo.backupLabel()
                    + " is newer than this plugin supports (" + CURRENT_CONFIG_VERSION + "). Keeping it as written.");
            return candidate;
        }

        boolean upgrading = configVersionInfo.shouldUpdateTo(CURRENT_CONFIG_VERSION);
        boolean freshConfigRequested = upgrading && existingConfig.getBoolean(FRESH_CONFIG_ON_VERSION_CHANGE_PATH, false);
        String updatedContent = bundledContent;
        if (!freshConfigRequested) {
            copyConfiguredValues(existingConfig, template);
            copyCustomValues(existingConfig, template);
            applyConfigMigrations(configVersionInfo, template);
            template.set("config-version", CURRENT_CONFIG_VERSION);
            updatedContent = template.saveToString();
        }
        RuntimeSettings candidate = validateRuntimeSettings(template);
        if (normalizeLineEndings(existingContent).equals(normalizeLineEndings(updatedContent))) {
            return candidate;
        }

        byte[] updated = updatedContent.getBytes(StandardCharsets.UTF_8);
        AtomicFileWrite.replace(path, staged -> {
            AtomicFileWrite.writeAndSync(staged, updated);
            validateStagedConfig(staged, updated);
            var permissions = Files.getFileAttributeView(path, PosixFileAttributeView.class);
            if (permissions != null) {
                Files.setPosixFilePermissions(staged, permissions.readAttributes().permissions());
            }
            ensureConfigUnchanged(path, previous);
            if (existingConfig.getBoolean(CONFIG_BACKUP_BEFORE_UPDATE_PATH, true)
                    && !backupManager.backupConfigBeforeVersionUpdate(configVersionInfo.backupLabel(),
                            CURRENT_CONFIG_VERSION, previous)) {
                throw new IOException("Could not verify a backup of the current config.yml");
            }
            ensureConfigUnchanged(path, previous);
        });

        if (freshConfigRequested) {
            getLogger().warning("Replaced config.yml version " + configVersionInfo.backupLabel()
                    + " with bundled defaults for config version " + CURRENT_CONFIG_VERSION + ".");
            sendFreshConfigReviewWarning();
        } else if (upgrading) {
            getLogger().info("Updated config.yml version " + configVersionInfo.backupLabel()
                    + " to " + CURRENT_CONFIG_VERSION + " and applied new defaults.");
        }
        return candidate;
    }

    private void validateStagedConfig(Path staged, byte[] expected) throws IOException {
        byte[] actual = Files.readAllBytes(staged);
        if (!Arrays.equals(expected, actual)) {
            throw new IOException("The staged config.yml is incomplete");
        }
        YamlConfiguration candidate = parseConfig(new String(actual, StandardCharsets.UTF_8), "staged config.yml");
        if (!candidate.isInt("config-version") || candidate.getInt("config-version") != CURRENT_CONFIG_VERSION) {
            throw new IOException("The staged config.yml has an unexpected schema version");
        }
    }

    private static void ensureConfigUnchanged(Path path, byte[] previous) throws IOException {
        if (!Arrays.equals(previous, Files.readAllBytes(path))) {
            throw new IOException("config.yml changed while the update was being prepared");
        }
    }

    private YamlConfiguration parseConfig(String content, String file) throws IOException {
        YamlConfiguration config = new YamlConfiguration();
        config.options().parseComments(true);
        try {
            config.loadFromString(content);
        } catch (InvalidConfigurationException exception) {
            throw new IOException("Could not load " + file + " as a Bukkit configuration. See the server log", exception);
        }
        return config;
    }

    private String decodeYaml(byte[] bytes, String file) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException exception) {
            throw new IOException(file + " must be saved as UTF-8", exception);
        }
    }

    private String readBundledConfigTemplate() throws IOException {
        try (InputStream inputStream = getResource(CONFIG_FILE_NAME)) {
            if (inputStream == null) {
                throw new IOException("Bundled config.yml is missing. Check the RustBeds JAR");
            }
            return decodeYaml(inputStream.readAllBytes(), "bundled config.yml");
        }
    }

    private void copyConfiguredValues(YamlConfiguration source, YamlConfiguration target) {
        for (String path : target.getKeys(true)) {
            if (target.isConfigurationSection(path) || !source.isSet(path)) {
                continue;
            }

            target.set(path, source.get(path));
        }
    }

    private void copyCustomValues(YamlConfiguration source, YamlConfiguration target) {
        for (String path : source.getKeys(true)) {
            if (REMOVED_CONFIG_PATHS.contains(path)) {
                continue;
            }

            if (target.contains(path)) {
                continue;
            }

            if (source.isConfigurationSection(path)) {
                target.createSection(path);
                copyComments(source, target, path);
                continue;
            }

            ensureParentSections(target, source, path);
            target.set(path, source.get(path));
            copyComments(source, target, path);
        }
    }

    private void applyConfigMigrations(ConfigVersionInfo version, YamlConfiguration target) {
        if (!version.shouldUpdateTo(5)) {
            return;
        }

        updateOldDefaultDouble(target, SAFE_LOCATION_VERTICAL_RADIUS_PATH,
                OLD_DEFAULT_SAFE_LOCATION_VERTICAL_RADIUS, DEFAULT_SAFE_LOCATION_VERTICAL_RADIUS);
        updateOldDefaultDouble(target, SAFE_LOCATION_REQUIRED_SPACE_HEIGHT_PATH,
                OLD_DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT, DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT);
    }

    private void updateOldDefaultDouble(YamlConfiguration config, String path, double oldDefault, double newDefault) {
        if (!config.isDouble(path) && !config.isInt(path)) {
            return;
        }

        if (Math.abs(config.getDouble(path) - oldDefault) <= CONFIG_DOUBLE_EPSILON) {
            config.set(path, newDefault);
        }
    }

    private void ensureParentSections(YamlConfiguration target, YamlConfiguration source, String path) {
        int separatorIndex = path.lastIndexOf('.');
        while (separatorIndex >= 0) {
            String parentPath = path.substring(0, separatorIndex);
            if (!target.isConfigurationSection(parentPath)) {
                target.createSection(parentPath);
                if (source.isConfigurationSection(parentPath)) {
                    copyComments(source, target, parentPath);
                }
            }
            separatorIndex = parentPath.lastIndexOf('.');
        }
    }

    private void copyComments(ConfigurationSection source, ConfigurationSection target, String path) {
        target.setComments(path, source.getComments(path));
        target.setInlineComments(path, source.getInlineComments(path));
    }

    private String normalizeLineEndings(String content) {
        return content.replace("\r\n", "\n");
    }

    private ConfigVersionInfo readConfigVersionInfo(YamlConfiguration config) throws IOException {
        if (!config.contains("config-version")) {
            return new ConfigVersionInfo(null, "missing");
        }
        Object value = config.get("config-version");
        if (value instanceof Integer || value instanceof Long || value instanceof BigInteger) {
            BigInteger version = new BigInteger(value.toString());
            if (version.signum() >= 0) {
                return new ConfigVersionInfo(version, value.toString());
            }
        }
        throw new IOException("config-version in config.yml must be a non-negative whole number");
    }

    private void sendFreshConfigReviewWarning() {
        getServer().getConsoleSender().sendMessage(ChatColor.RED
                + "[RustBeds WARNING] backups.config.fresh-on-version-change is enabled. Review plugins/"
                + getDataFolder().getName()
                + "/config.yml before allowing players to join because custom settings were reset to defaults.");
    }

    private record ConfigVersionInfo(BigInteger version, String backupLabel) {
        private boolean isNewerThan(int currentConfigVersion) {
            return version != null && version.compareTo(BigInteger.valueOf(currentConfigVersion)) > 0;
        }

        private boolean shouldUpdateTo(int currentConfigVersion) {
            return version == null || version.compareTo(BigInteger.valueOf(currentConfigVersion)) < 0;
        }
    }

    private record RuntimeSettings(YamlConfiguration config, Map<String, String> messages) {
    }
}
