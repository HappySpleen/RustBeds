package me.happy.rustbeds;

import io.papermc.paper.block.bed.BedRuleResult;
import me.happy.rustbeds.gui.BedStatus;
import me.happy.rustbeds.gui.BedMenuEntry;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.BedsUtils.Presence;
import me.happy.rustbeds.utils.DatabaseBackupChecks;
import me.happy.rustbeds.utils.LegacyImportChecks;
import me.happy.rustbeds.utils.PlayerUtils;
import net.kyori.adventure.util.TriState;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/** Runs the gameplay preflight with real Paper blocks, worlds and SQLite stores. */
public final class RegistrationQuotaProbe extends JavaPlugin {
    private final UUID playerId = UUID.randomUUID();
    private final List<String> messages = new ArrayList<>();
    private World playerWorld;
    private RustBeds rustBeds;
    private Inventory skinMenu;
    private boolean finished;

    @Override
    public void onEnable() {
        rustBeds = RustBeds.getInstance();
        Bukkit.getScheduler().runTask(this, () -> {
            try {
                RespawnMenuBudgetChecks.installLocalProfiles(rustBeds);
                if (Boolean.getBoolean("rustbeds.probe.worldguard")) {
                    WorldGuardChecks.run(rustBeds, Bukkit.getWorlds().getFirst());
                    getLogger().info("WORLDGUARD_PROBE_PASSED");
                    finish(null);
                    return;
                }
                if (Boolean.getBoolean("rustbeds.probe.sleepsync")) {
                    SleepSyncChecks.run(this, rustBeds, Bukkit.getWorlds().getFirst(), this::finish);
                    return;
                }
                if (Boolean.getBoolean("rustbeds.probe.straw-beds-restart")) {
                    StrawBedChecks.verifyRestart(this, rustBeds, Bukkit.getWorlds().getFirst(), failure -> {
                        if (failure == null) {
                            getLogger().info("STRAW_BED_RESTART_PROBE_PASSED");
                        }
                        finish(failure);
                    });
                    return;
                }
                if (Boolean.getBoolean("rustbeds.probe.straw-beds-only")) {
                    playerWorld = Bukkit.getWorlds().getFirst();
                    runStrawBedChecks(failure -> {
                        if (failure != null) {
                            finish(failure);
                            return;
                        }
                        try {
                            StrawBedChecks.stageRestartWear(this, rustBeds, playerWorld, this::finish);
                        } catch (Exception | AssertionError | LinkageError stagingFailure) {
                            finish(stagingFailure);
                        }
                    });
                    return;
                }
                runChecks();
                getLogger().info("REGISTRATION_QUOTA_PROBE_PASSED");
                RegistrationInteractionChecks.run(this, rustBeds, playerWorld);
                getLogger().info("REGISTRATION_INTERACTION_PROBE_PASSED");
                SpawnEventOrderingChecks.run(this, rustBeds, playerWorld);
                getLogger().info("SPAWN_EVENT_ORDERING_PROBE_PASSED");
                AuditLogChecks.run(rustBeds, playerWorld);
                getLogger().info("AUDIT_LOG_FORMAT_PROBE_PASSED");
                OwnershipTransactionChecks.run(rustBeds, playerWorld);
                getLogger().info("OWNERSHIP_TRANSACTION_PROBE_PASSED");
                SavedPointPersistenceChecks.run(rustBeds, playerWorld);
                getLogger().info("SAVED_POINT_PERSISTENCE_PROBE_PASSED");
                LegacyImportChecks.run(rustBeds, playerWorld);
                getLogger().info("LEGACY_IMPORT_PROBE_PASSED");
                ConfigMigrationChecks.run(rustBeds);
                getLogger().info("CONFIG_MIGRATION_PROBE_PASSED");
                RuntimeConfigChecks.run(rustBeds, playerWorld, Bukkit.getWorlds().get(1));
                getLogger().info("RUNTIME_CONFIG_PROBE_PASSED");
                DatabaseBackupChecks.run(rustBeds);
                getLogger().info("DATABASE_BACKUP_PROBE_PASSED");
                RespawnSafetyChecks.run(rustBeds, playerWorld);
                getLogger().info("RESPAWN_SAFETY_PROBE_PASSED");
                RespawnMenuBudgetChecks.run(rustBeds, playerWorld);
                skinMenu = Bukkit.createInventory(null, 9);
                rustBeds.getMenuHeads().setHead(skinMenu, 0, playerId, new ItemStack(Material.PLAYER_HEAD));
                getLogger().info("RESPAWN_MENU_BUDGET_PROBE_PASSED");
                InventoryDragChecks.run(this);
                getLogger().info("INVENTORY_DRAG_PROBE_PASSED");
                ExplosionCleanupChecks.run(this, rustBeds, playerWorld, this::runOfflineNoticeChecks);
            } catch (Exception | AssertionError | LinkageError failure) {
                finish(failure);
            }
        });
    }

    private void runOfflineNoticeChecks(Throwable failure) {
        if (failure == null) {
            OfflineNoticeChecks.run(this, rustBeds, playerWorld, this::runAdminChecks);
        } else {
            finish(failure);
        }
    }

    private void runAdminChecks(Throwable failure) {
        if (failure == null) {
            AdminPermissionChecks.run(this, rustBeds, playerWorld, this::finishAdminChecks);
        } else {
            finish(failure);
        }
    }

    private void finishAdminChecks(Throwable failure) {
        if (failure != null) {
            finish(failure);
            return;
        }
        getLogger().info("ADMIN_PERMISSION_PROBE_PASSED");
        var profile = ((SkullMeta) skinMenu.getItem(0).getItemMeta()).getPlayerProfile();
        if (profile == null || !playerId.equals(profile.getId()) || !profile.hasTextures()) {
            finish(new AssertionError("Paper did not apply the offline menu skin"));
            return;
        }
        getLogger().info("OFFLINE_MENU_SKIN_PROBE_PASSED");
        if (Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core")) {
            TeleportCompletionChecks.run(this, rustBeds, playerWorld, this::runUpdateCheckerChecks);
        } else {
            runUpdateCheckerChecks(null);
        }
    }

    private void runRespawnSessionChecks(Throwable failure) {
        if (failure == null) {
            runStrawBedChecks(result -> {
                if (result == null) {
                    RespawnSessionChecks.run(this, rustBeds, playerWorld, this::finish);
                } else {
                    finish(result);
                }
            });
        } else {
            finish(failure);
        }
    }

    private void runStrawBedChecks(java.util.function.Consumer<Throwable> finish) {
        StrawBedChecks.run(this, rustBeds, playerWorld, result -> {
            if (result == null) {
                getLogger().info("STRAW_BED_PROBE_PASSED");
                RespawnSessionChecks.runStrawBeds(this, rustBeds, playerWorld, finish);
            } else {
                finish.accept(result);
            }
        });
    }

    private void runUpdateCheckerChecks(Throwable failure) {
        if (failure != null) {
            finish(failure);
            return;
        }
        try {
            UpdateCheckerChecks.run(this, rustBeds, this::runRespawnSessionChecks);
        } catch (Exception | AssertionError checkFailure) {
            finish(checkFailure);
        }
    }

    private void finish(Throwable failure) {
        if (finished) {
            return;
        }
        finished = true;
        if (failure != null) {
            getLogger().log(Level.SEVERE, "RUSTBEDS_PROBE_FAILED: " + failure, failure);
        } else {
            getLogger().info("RUSTBEDS_PREFLIGHT_PASSED");
        }
        Bukkit.shutdown();
    }

    private void runChecks() throws Exception {
        rustBeds.getConfig().set("link-worlds", true);
        rustBeds.getConfig().set("max-beds", 2);
        rustBeds.getConfig().set("respawn-anchors-enabled", true);
        World home = Bukkit.getWorlds().getFirst();
        WorldCreator remoteWorld = new WorldCreator("quota_test_remote")
                .type(WorldType.FLAT).keepSpawnLoaded(TriState.FALSE);
        playerWorld = remoteWorld.createWorld();
        Player player = fakePlayer();
        Block oldBed = placeBed(playerWorld, 0);
        Block oldAnchor = placeAnchor(playerWorld, 4);
        registerBed(player, oldBed);
        registerAnchor(player, oldAnchor);
        int registeredMessages = messages.size();
        registerBed(player, oldBed);
        registerAnchor(player, oldAnchor);
        require(messages.size() == registeredMessages, "interacting with already owned points at quota is a no-op");
        String bedId = BedsUtils.getRespawnPointUuid(oldBed);
        String anchorId = BedsUtils.getRespawnPointUuid(oldAnchor);
        BedData bed = savedPoint(bedId);
        BedData anchor = savedPoint(anchorId);
        require(BedsUtils.checksIfBedExists(bed, bedId) == Presence.PRESENT, "registered bed is present");
        require(BedsUtils.checksIfBedExists(anchor, anchorId) == Presence.PRESENT, "registered anchor is present");
        require(Bukkit.unloadWorld(playerWorld, true), "remote world unloaded");
        playerWorld = home;
        Block newBed = placeBed(home, 0);
        Block newAnchor = placeAnchor(home, 4);

        File database = new File(rustBeds.getDataFolder(), "respawn-points.db");
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + database.getAbsolutePath())) {
            try (var statement = db.createStatement()) {
                statement.executeUpdate("UPDATE player_beds SET is_primary = 0");
            }
            int version = dataVersion(db);
            require(BedsUtils.checksIfBedExists(bed, bedId) == Presence.UNVERIFIABLE, "unloaded bed is unverifiable");
            require(BedsUtils.checksIfBedExists(anchor, anchorId) == Presence.UNVERIFIABLE,
                    "unloaded anchor is unverifiable");
            requireUnavailableMenus(player, bedId, bed);
            requireUnavailableMenus(player, anchorId, anchor);
            require(PlayerUtils.getPlayerBedsCount(player) == 2, "both unloaded points count with linked worlds");
            assertRegistrationBlocked(player, newBed, newAnchor);
            require(dataVersion(db) == version, "quota checks and denied registrations made no database writes");
            require(savedPoint(bedId) != null && savedPoint(anchorId) != null, "unloaded ownership survives");

            rustBeds.getConfig().set("link-worlds", false);
            require(PlayerUtils.getPlayerBedsCount(player) == 0, "other worlds do not count when unlinked");
            registerBed(player, newBed);
            registerAnchor(player, newAnchor);
            require(PlayerUtils.getPlayerBedsCount(player) == 2, "both local registrations succeeded");
            require(savedPoint(bedId) != null && savedPoint(anchorId) != null, "registration preserved remote rows");

            playerWorld = remoteWorld.createWorld();
            oldBed = bed.getBedLocation().getBlock();
            oldAnchor = anchor.getBedLocation().getBlock();
            require(BedsUtils.verifyRespawnPoint(bed, bedId) == Presence.PRESENT, "bed is verified after reload");
            require(BedsUtils.verifyRespawnPoint(anchor, anchorId) == Presence.PRESENT, "anchor is verified after reload");
            playerWorld = home;
            rustBeds.getConfig().set("link-worlds", true);
            Block extraBed = placeBed(home, 8);
            Block extraAnchor = placeAnchor(home, 12);
            checkRegistryFailure(db, "bed_blocks", player, bedId, bed, extraBed, extraAnchor);
            checkRegistryFailure(db, "respawn_anchors", player, anchorId, anchor, extraBed, extraAnchor);
            withUnavailableTable(db, "player_beds", () -> {
                try {
                    PlayerUtils.getPlayerBedsCount(player);
                    throw new AssertionError("failed ownership read appeared to succeed");
                } catch (SQLException expected) {
                    assertRegistrationBlocked(player, extraBed, extraAnchor);
                }
            });

            oldBed.setType(Material.AIR, false);
            require(BedsUtils.checksIfBedExists(bed, bedId) == Presence.ABSENT, "removed block is confirmed absent");
            require(BedsUtils.checksIfBedExists(anchor, UUID.randomUUID().toString()) == Presence.ABSENT,
                    "UUID mismatch is confirmed absent");
            require(PlayerUtils.getPlayerBedsCount(player) == 3 && savedPoint(bedId) != null,
                    "confirmed absence frees a slot and preserves the row");
            new BedDestroyedListener(rustBeds).onBlockBreak(new BlockBreakEvent(oldAnchor, player));
            require(savedPoint(anchorId) == null && BedsUtils.getRespawnPointUuid(oldAnchor) == null,
                    "verified destruction removed anchor ownership and its registry entry");
            String newBedId = BedsUtils.getRespawnPointUuid(newBed);
            new BedDestroyedListener(rustBeds).onBlockBreak(new BlockBreakEvent(newBed, player));
            require(savedPoint(newBedId) == null && BedsUtils.getRespawnPointUuid(newBed) == null,
                    "verified destruction removed bed ownership and its registry entry");
            require(savedPoint(bedId) != null && PlayerUtils.getPlayerBedsCount(player) == 1,
                    "verified deletion left other ownership intact");
        }
    }

    private void checkRegistryFailure(Connection db, String table, Player player, String uuid, BedData data,
            Block extraBed, Block extraAnchor) throws Exception {
        withUnavailableTable(db, table, () -> {
            require(BedsUtils.checksIfBedExists(data, uuid) == Presence.UNVERIFIABLE, table + " read failure status");
            requireUnavailableMenus(player, uuid, data);
            require(PlayerUtils.getPlayerBedsCount(player) == 4, table + " failure preserves quota");
            int version = dataVersion(db);
            registerBed(player, extraBed);
            registerAnchor(player, extraAnchor);
            rustBeds.getConfig().set("max-beds", 5);
            try {
                if (data.isRespawnAnchor()) {
                    registerAnchor(player, extraAnchor);
                } else {
                    registerBed(player, extraBed);
                }
            } finally {
                rustBeds.getConfig().set("max-beds", 2);
            }
            require(dataVersion(db) == version, table + " read failure caused no database writes");
        });
        require(BedsUtils.verifyRespawnPoint(data, uuid) == Presence.PRESENT, "registry recovers after read failure");
        require(BedsUtils.getRespawnPointUuid(extraBed) == null && BedsUtils.getRespawnPointUuid(extraAnchor) == null,
                "failed registration did not reserve a block UUID");
    }

    private void requireUnavailableMenus(Player player, String uuid, BedData data) throws Exception {
        var playerStatus = RespawnMenuHandler.class.getDeclaredMethod("createMenuEntry", Player.class, String.class,
                BedData.class, int.class, boolean.class);
        playerStatus.setAccessible(true);
        var row = (BedMenuEntry) playerStatus.invoke(null, player, uuid, data, 1, false);
        require(row.status() == BedStatus.UNVERIFIABLE && row.liveMaterial() == null && row.maxCharges() == 0,
                "unavailable player menu rows omit live details");
        var adminStatus = AdminBedsMenuHandler.class.getDeclaredMethod("resolveStatus", BedsUtils.PointInspection.class);
        adminStatus.setAccessible(true);
        require(adminStatus.invoke(null, BedsUtils.inspectRespawnPoint(data, uuid)) == BedStatus.UNVERIFIABLE,
                "admin menu marks unverifiable destinations unavailable");
    }

    private void assertRegistrationBlocked(Player player, Block bed, Block anchor) {
        int before = messages.size();
        registerBed(player, bed);
        registerAnchor(player, anchor);
        require(messages.size() == before + 2, "both registration attempts reported denial");
        require(BedsUtils.getRespawnPointUuid(bed) == null && BedsUtils.getRespawnPointUuid(anchor) == null,
                "denied registration did not reserve either block UUID");
    }

    private void registerBed(Player player, Block bed) {
        RegistrationInteractionChecks.bedEnter(player, bed, BedRuleResult.ALLOWED).callEvent();
    }

    private void registerAnchor(Player player, Block anchor) {
        RegistrationInteractionChecks.chargeAnchor(anchor);
        RegistrationInteractionChecks.anchorClick(player, anchor, EquipmentSlot.HAND).callEvent();
        var event = RegistrationInteractionChecks.anchorSpawn(player, anchor.getLocation());
        event.callEvent();
        require(event.isCancelled() && !event.willNotifyPlayer(), "anchor spawn remains managed by RustBeds");
    }

    private Player fakePlayer() {
        return (Player) Proxy.newProxyInstance(getClassLoader(), new Class<?>[] {Player.class}, (proxy, method, args) ->
                switch (method.getName()) {
                    case "getWorld" -> playerWorld;
                    case "getLocation" -> new Location(playerWorld, 0, 100, 0);
                    case "getUniqueId" -> playerId;
                    case "getName" -> "QuotaProbe";
                    case "getEffectivePermissions" -> Set.of();
                    case "getPersistentDataContainer" -> playerWorld.getPersistentDataContainer();
                    case "sendMessage" -> {
                        messages.add(String.valueOf(args[0]));
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private BedData savedPoint(String uuid) {
        require(uuid != null, "expected a registered UUID");
        var data = rustBeds.getPlayerBedStore().loadPlayerBeds(playerId);
        return data == null ? null : data.getPlayerBedData().get(uuid);
    }

    static Block placeBed(World world, int x) {
        return placeBed(world, x, Material.RED_BED);
    }

    static Block placeBed(World world, int x, Material material) {
        Block head = world.getBlockAt(x, 100, 0);
        Block foot = head.getRelative(BlockFace.WEST);
        Bed bed = (Bed) Bukkit.createBlockData(material);
        bed.setFacing(BlockFace.EAST);
        bed.setPart(Bed.Part.HEAD);
        head.setBlockData(bed, false);
        bed.setPart(Bed.Part.FOOT);
        foot.setBlockData(bed, false);
        return head;
    }

    static Block placeAnchor(World world, int x) {
        Block anchor = world.getBlockAt(x, 100, 0);
        anchor.setType(Material.RESPAWN_ANCHOR, false);
        return anchor;
    }

    private static int dataVersion(Connection db) throws SQLException {
        try (var statement = db.createStatement(); var rows = statement.executeQuery("PRAGMA data_version")) {
            require(rows.next(), "SQLite reported a data version");
            return rows.getInt(1);
        }
    }

    private static void withUnavailableTable(Connection db, String table, CheckedAction action) throws Exception {
        try (var statement = db.createStatement()) {
            statement.executeUpdate("ALTER TABLE " + table + " RENAME TO unavailable_" + table);
            try {
                action.run();
            } finally {
                statement.executeUpdate("ALTER TABLE unavailable_" + table + " RENAME TO " + table);
            }
        }
    }

    static void require(boolean condition, String detail) {
        if (!condition) {
            throw new AssertionError(detail);
        }
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
