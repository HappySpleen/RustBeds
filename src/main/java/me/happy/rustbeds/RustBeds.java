package me.happy.rustbeds;

import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import me.happy.rustbeds.commands.RespawnMenuCommand;
import me.happy.rustbeds.gui.BedrockMenus;
import me.happy.rustbeds.listeners.*;
import me.happy.rustbeds.metrics.MetricsBootstrap;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.AtomicFileWrite;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.BackupManager;
import me.happy.rustbeds.utils.BedBlockStore;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.RespawnAnchorStore;
import me.happy.rustbeds.utils.UpdateChecker;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.configuration.Configuration;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.Permissible;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.stream.Stream;

public final class RustBeds extends JavaPlugin {
    private static final int CURRENT_CONFIG_VERSION = 11;
    private static final String CONFIG_FILE_NAME = "config.yml";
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
    private static final double DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT = 1.5D;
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

    private Configuration messages;
    private BackupManager backupManager;
    private PlayerBedStore playerBedStore;
    private BedBlockStore bedBlockStore;
    private RespawnAnchorStore respawnAnchorStore;
    private UpdateChecker updateChecker;
    private BedrockMenus bedrockMenus;

    private static RustBeds instance;

    @Override
    public void onEnable() {
        instance = this;

        migrateLegacyDataFolder();
        backupManager = new BackupManager(this);
        initializeConfig();
        createLanguageConfig();
        MetricsBootstrap.start(this);
        backupManager.runStartupDatabaseBackups();
        try {
            bedBlockStore = new BedBlockStore(getDataFolder());
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not open the RustBeds bed registry", exception);
        }
        getServer().getPluginManager().registerEvents(new LegacyBedMigrationListener(bedBlockStore), this);
        playerBedStore = new PlayerBedStore(this);
        respawnAnchorStore = new RespawnAnchorStore(this);
        AuditLog.initialize(this);
        updateChecker = new UpdateChecker(this);
        bedrockMenus = new BedrockMenus(this);

        getServer().getPluginManager().registerEvents(new PlayerRespawnListener(this), this);
        getServer().getPluginManager().registerEvents(new RespawnMenuHandler(this), this);
        getServer().getPluginManager().registerEvents(new BedMenuInputListener(this), this);
        getServer().getPluginManager().registerEvents(new AdminBedsMenuHandler(this), this);
        getServer().getPluginManager().registerEvents(new BedDestroyedListener(this), this);
        getServer().getPluginManager().registerEvents(new PlayerGetsOnBedListener(this), this);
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

    public BedrockMenus getBedrockMenus() {
        return bedrockMenus;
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

    // get message of selected language
    public String getMessages(String path) {
        return this.messages.getString(path);
    }

    public String message(String path, String fallback) {
        String value = getMessages(path);
        if (value == null || value.isBlank()) {
            value = fallback;
        }
        return ChatColor.translateAlternateColorCodes('&', value);
    }

    public String registrationSuccessMessage(BedData.RespawnPointType respawnPointType) {
        if (respawnPointType == BedData.RespawnPointType.ANCHOR) {
            return message("anchor-registered-successfully-message", "Respawn Anchor Registered Successfully");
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
        List<String> denylist = getConfig().getStringList("denylist");
        List<String> allowlist = getConfig().getStringList("allowlist");
        return !denylist.contains(worldName) && (allowlist.contains(worldName) || allowlist.isEmpty());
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
        return Math.max(0, getConfig().getInt("safe-location-search.horizontal-radius-blocks", 2));
    }

    public double getSafeLocationVerticalRadiusBlocks() {
        return Math.max(0.0D, getConfig().getDouble(SAFE_LOCATION_VERTICAL_RADIUS_PATH,
                DEFAULT_SAFE_LOCATION_VERTICAL_RADIUS));
    }

    public double getSafeLocationRequiredSpaceHeightBlocks() {
        return Math.max(0.0625D, getConfig().getDouble(SAFE_LOCATION_REQUIRED_SPACE_HEIGHT_PATH,
                DEFAULT_SAFE_LOCATION_REQUIRED_SPACE_HEIGHT));
    }

    public boolean hasAdminPermission(CommandSender sender) {
        return sender.hasPermission(ADMIN_PERMISSION) || sender.hasPermission(LEGACY_ADMIN_PERMISSION);
    }

    public boolean hasSkipCooldownPermission(Permissible permissible) {
        return permissible.hasPermission(SKIP_COOLDOWN_PERMISSION)
                || permissible.hasPermission(LEGACY_SKIP_COOLDOWN_PERMISSION);
    }

    public void reloadPluginSettings() {
        initializeConfig();
        createLanguageConfig();
        playerBedStore.reload();
        respawnAnchorStore.reload();
        AuditLog.initialize(this);
        if (updateChecker != null) {
            updateChecker.reload();
        }
    }

    @Override
    public void onDisable() {
        if (updateChecker != null) {
            updateChecker.shutdown();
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

    private void createLanguageConfig() {
        String lang = this.getConfig().getString("lang");
        InputStream input;
        try { // tries getting selected languages
            input = getClass().getClassLoader().getResourceAsStream("languages/{key}.yml".replace("{key}", lang));
            this.messages = YamlConfiguration.loadConfiguration(new InputStreamReader(input));
        } catch (Exception e) { // else sets enUS as default
            input = getClass().getClassLoader().getResourceAsStream("languages/enUS.yml");
            this.messages = YamlConfiguration.loadConfiguration(new InputStreamReader(input));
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
            Files.move(source, target);
            getLogger().info("Migrated " + fileName + " from plugins/"
                    + LEGACY_PLUGIN_FOLDER_NAME + " to plugins/" + getDataFolder().getName() + ".");
        } catch (IOException exception) {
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

    private void initializeConfig() {
        if (backupManager == null) {
            backupManager = new BackupManager(this);
        }

        File dataFolder = getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            getLogger().warning("Could not create plugin data folder at " + dataFolder.getAbsolutePath() + ".");
        }

        File configFile = new File(dataFolder, CONFIG_FILE_NAME);
        try {
            if (!configFile.exists()) {
                saveDefaultConfig();
            } else {
                mergeConfigWithTemplate(configFile);
            }
        } catch (IOException | InvalidConfigurationException exception) {
            getLogger().severe("Could not update config.yml: " + exception.getMessage());
        }

        reloadConfig();
    }

    private void mergeConfigWithTemplate(File configFile) throws IOException, InvalidConfigurationException {
        Path path = configFile.toPath().toRealPath();
        byte[] previous = Files.readAllBytes(path);
        String existingContent = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(previous)).toString();
        YamlConfiguration existingConfig = loadConfigWithComments(existingContent);
        ConfigVersionInfo configVersionInfo = readConfigVersionInfo(existingConfig);
        if (configVersionInfo.isNewerThan(CURRENT_CONFIG_VERSION)) {
            getLogger().warning("config.yml version " + configVersionInfo.backupLabel()
                    + " is newer than this plugin supports (" + CURRENT_CONFIG_VERSION + "). Keeping it as written.");
            return;
        }

        boolean upgrading = configVersionInfo.shouldUpdateTo(CURRENT_CONFIG_VERSION);
        boolean freshConfigRequested = upgrading && existingConfig.getBoolean(FRESH_CONFIG_ON_VERSION_CHANGE_PATH, false);
        String updatedContent = readBundledConfigTemplate();
        if (!freshConfigRequested) {
            YamlConfiguration mergedConfig = loadConfigWithComments(updatedContent);
            copyConfiguredValues(existingConfig, mergedConfig);
            copyCustomValues(existingConfig, mergedConfig);
            applyConfigMigrations(configVersionInfo, mergedConfig);
            mergedConfig.set("config-version", CURRENT_CONFIG_VERSION);
            updatedContent = mergedConfig.saveToString();
        }
        if (normalizeLineEndings(existingContent).equals(normalizeLineEndings(updatedContent))) {
            return;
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
    }

    private void validateStagedConfig(Path staged, byte[] expected) throws IOException {
        byte[] actual = Files.readAllBytes(staged);
        if (!Arrays.equals(expected, actual)) {
            throw new IOException("The staged config.yml is incomplete");
        }
        try {
            YamlConfiguration candidate = loadConfigWithComments(new String(actual, StandardCharsets.UTF_8));
            if (!candidate.isInt("config-version") || candidate.getInt("config-version") != CURRENT_CONFIG_VERSION) {
                throw new IOException("The staged config.yml has an unexpected schema version");
            }
        } catch (InvalidConfigurationException exception) {
            throw new IOException("The staged config.yml is not valid YAML", exception);
        }
    }

    private static void ensureConfigUnchanged(Path path, byte[] previous) throws IOException {
        if (!Arrays.equals(previous, Files.readAllBytes(path))) {
            throw new IOException("config.yml changed while the update was being prepared");
        }
    }

    private YamlConfiguration loadConfigWithComments(String content) throws InvalidConfigurationException {
        YamlConfiguration config = new YamlConfiguration();
        config.options().parseComments(true);
        config.loadFromString(content);
        return config;
    }

    private String readBundledConfigTemplate() throws IOException {
        try (InputStream inputStream = Objects.requireNonNull(getResource(CONFIG_FILE_NAME),
                "Bundled config.yml is missing")) {
            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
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

    private ConfigVersionInfo readConfigVersionInfo(YamlConfiguration config) {
        if (!config.contains("config-version")) {
            return new ConfigVersionInfo(null, "missing");
        }
        Object value = config.get("config-version");
        if (value instanceof Integer || value instanceof Long || value instanceof BigInteger) {
            return new ConfigVersionInfo(new BigInteger(value.toString()), value.toString());
        }
        return new ConfigVersionInfo(null, "invalid");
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
}
