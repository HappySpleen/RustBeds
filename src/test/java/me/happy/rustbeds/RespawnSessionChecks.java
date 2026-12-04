package me.happy.rustbeds;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import me.happy.rustbeds.gui.RespawnMenuHolder;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.BedMenuInputListener;
import me.happy.rustbeds.listeners.PlayerJoinListener;
import me.happy.rustbeds.listeners.PlayerRespawnListener;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PendingSpawn;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.PluginKeys;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import org.geysermc.cumulus.component.ButtonComponent;
import org.geysermc.cumulus.form.Form;
import org.geysermc.cumulus.form.SimpleForm;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.options.ImportWorldOptions;
import testsupport.floodgate.FormProbeProvider;
import testsupport.floodgate.FormProbeProvider.SendFailure;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Runs Java inventory and Bedrock form lifecycles using Paper's scheduler and simulated clients. */
final class RespawnSessionChecks {
    private static final int UNLOADED_POINT_X = 1_000_032;
    private final JavaPlugin probe;
    private final RustBeds plugin;
    private final World world;
    private final FormProbeProvider forms;
    private final PlayerRespawnListener respawns;
    private final RespawnMenuHandler menus;
    private final Location defaultSpawn;
    private final String pointId = UUID.randomUUID().toString();
    private final TestPlayer java;
    private final TestPlayer bedrock;
    private final TestPlayer menuViewer;
    private final TestPlayer deliveryPlayer;
    private final List<TestPlayer> clients;
    private Form previousForm;
    private InventoryView previousView;
    private String coolingPointId;
    private TestPlayer unavailablePlayer;
    private PendingSpawn unavailableSpawn;
    private TestPlayer redirectedPlayer;
    private Location confirmedDestination;
    private InventoryView firstManagePage;
    private InventoryView reopenedManageView;
    private String selectedRowId;
    private TestPlayer snapshotViewer;
    private Block snapshotAnchor;
    private String snapshotAnchorId;
    private Object previousDetailsLayout;
    private World policyWorld;
    private String policyPointId;
    private byte[] savedPolicyConfig;
    private Form recoveredManageMenu;
    private int teleportsAfterDeliveryFailure;

    private RespawnSessionChecks(JavaPlugin probe, RustBeds plugin, World world) {
        this.probe = probe;
        this.plugin = plugin;
        this.world = world;
        this.forms = (FormProbeProvider) Bukkit.getPluginManager().getPlugin("floodgate");
        respawns = new PlayerRespawnListener(plugin);
        menus = new RespawnMenuHandler(plugin);
        defaultSpawn = new Location(world, 128.5, 101, 8.5, 137.25f, -24.5f);
        java = new TestPlayer(false);
        bedrock = new TestPlayer(true);
        menuViewer = new TestPlayer(false);
        deliveryPlayer = new TestPlayer(true);
        clients = List.of(java, bedrock);
        var bed = RegistrationQuotaProbe.placeBed(world, 124);
        world.getBlockAt(125, 99, 0).setType(Material.STONE, false);
        world.addPluginChunkTicket(125 >> 4, -1, probe);
        world.addPluginChunkTicket(125 >> 4, 0, probe);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), pointId);
        plugin.getConfig().set("command-on-spawn", "");
        plugin.getConfig().set("teleport-provider", "vanilla");
        plugin.getConfig().set("spawn-on-sky", true);
        plugin.getConfig().set("respawn-menu-timeout-seconds", 1L);
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 35L);
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        try {
            var checks = new RespawnSessionChecks(probe, plugin, world);
            var steps = new ArrayDeque<>(List.of(
                    new Step(2L, checks::clickNextManagePage),
                    new Step(2L, checks::clickDisplayedPoint),
                    new Step(2L, checks::closeAndReopenManageMenu),
                    new Step(2L, checks::verifyReopenedManageMenu),
                    new Step(1L, checks::verifyManageClose),
                    new Step(1L, checks::checkProtectionRestoration),
                    new Step(1L, checks::checkSpawnCodec),
                    new Step(3L, checks::checkUnresolvedJoin),
                    new Step(3L, checks::loadWorldAndRecover),
                    new Step(3L, checks::checkRecoveryAtConfirmedDestination),
                    new Step(1L, checks::verifyConfirmedRecovery),
                    new Step(3L, checks::noSavedPoints),
                    new Step(3L, checks::onlyCoolingPoints),
                    new Step(24L, checks::startLongDelay),
                    new Step(18L, checks::beforeDisplay),
                    new Step(3L, checks::managementAndReopen),
                    new Step(19L, checks::verifyViewReplacement),
                    new Step(5L, checks::verifyTimeoutAndStartReplacement),
                    new Step(23L, checks::replaceDeathSession),
                    new Step(10L, checks::verifyOldDeadline),
                    new Step(26L, checks::quitFromOpenMenus),
                    new Step(4L, checks::verifyQuitAndRejoin),
                    new Step(3L, checks::startDelayedQuit),
                    new Step(24L, checks::quitBeforeDisplay),
                    new Step(4L, checks::verifyQuitAndRejoin),
                    new Step(4L, checks::startImmediateMenus),
                    new Step(4L, checks::closeCurrentMenus),
                    new Step(4L, checks::startCooldownRefresh),
                    new Step(23L, checks::expireCooldown),
                    new Step(4L, checks::verifyCooldownRefresh),
                    new Step(1L, checks::verifyStaleFormSelection),
                    new Step(2L, checks::openSnapshotDetails),
                    new Step(2L, checks::verifySnapshotDetails),
                    new Step(2L, checks::verifyRebuiltList),
                    new Step(2L, checks::openAnchorPreviewDetails),
                    new Step(2L, checks::verifyAnchorPreviewDetails),
                    new Step(2L, checks::selectStaleAnchorAction),
                    new Step(2L, checks::verifyStaleAnchorAction),
                    new Step(1L, checks::checkLegacyBedDestination),
                    new Step(6L, checks::startWorldPolicyMenus),
                    new Step(5L, checks::reloadWorldPolicy),
                    new Step(20L, checks::checkStaleWorldChoices),
                    new Step(4L, checks::verifyWorldPolicyTimeout),
                    new Step(4L, checks::chooseReenabledPoint),
                    new Step(1L, checks::verifyReenabledPoint),
                    new Step(1L, () -> checks.deliveryPlayer.savePoint(0L))));
            for (SendFailure failure : SendFailure.values()) {
                steps.add(new Step(2L, () -> checks.failManageDelivery(failure)));
                steps.add(new Step(2L, checks::dismissRecoveredManageMenu));
                steps.add(new Step(6L, () -> checks.failDeathDelivery(failure)));
                steps.add(new Step(3L, checks::respondToFailedDeathForm));
                steps.add(new Step(1L, checks::verifyLateDeathResponse));
            }
            steps.add(new Step(5L, checks::startDismissedDeathMenu));
            steps.add(new Step(5L, checks::dismissDeathMenu));
            steps.add(new Step(1L, checks::verifyDismissedDeathMenu));
            steps.add(new Step(4L, checks::startForDisable));
            steps.add(new Step(4L, checks::disableWithMenusOpen));
            steps.add(new Step(10L, checks::verifyDisabled));
            checks.runStep(steps, finish);
        } catch (Exception | AssertionError | LinkageError failure) {
            finish.accept(failure);
        }
    }

    private void clickNextManagePage() {
        var points = new PlayerBedsData();
        for (int index = 0; index < 46; index++) {
            points.getPlayerBedData().put(UUID.randomUUID().toString(),
                    new BedData(BedData.RespawnPointType.BED, "Page fixture " + index, Material.RED_BED,
                            "1024:100:" + index, "1025:100:" + index, world.getName(), 0L, false));
        }
        require(plugin.getPlayerBedStore().savePlayerBeds(menuViewer.id, points), "saved points for a two-page menu");
        RespawnMenuHandler.openManageMenu(menuViewer.player, 0);
        firstManagePage = menuViewer.view;

        click(firstManagePage, 47);
        click(firstManagePage, 53);
        click(firstManagePage, 53);
        click(firstManagePage, 49);
        require(menuViewer.view == firstManagePage, "rapid clicks leave the original view open during the transaction");
    }

    private void clickDisplayedPoint() {
        InventoryView secondPage = menuViewer.view;
        var holder = (RespawnMenuHolder) secondPage.getTopInventory().getHolder();
        require(secondPage != firstManagePage && holder.getPage() == 1, "only the first page transition ran");
        var top = secondPage.getTopInventory();
        selectedRowId = top.getItem(0).getItemMeta().getPersistentDataContainer()
                .get(PluginKeys.uuid(), PersistentDataType.STRING);
        require(selectedRowId != null, "the second page has a point ID");
        click(firstManagePage, 49);
        click(secondPage, 0);
        top.setItem(0, firstManagePage.getTopInventory().getItem(0));
        require(menuViewer.view == secondPage, "the row click opens the action view on a later tick");
    }

    private void closeAndReopenManageMenu() {
        var holder = (RespawnMenuHolder) menuViewer.view.getTopInventory().getHolder();
        require(holder.getViewType() == RespawnMenuHolder.ViewType.ACTIONS && selectedRowId.equals(holder.getBedUuid()),
                "the action view uses the captured row ID after the slot changes");
        click(menuViewer.view, 26);
        menuViewer.close(InventoryCloseEvent.Reason.PLAYER);
        RespawnMenuHandler.openManageMenu(menuViewer.player, 0);
        reopenedManageView = menuViewer.view;
    }

    private void verifyReopenedManageMenu() throws Exception {
        require(menuViewer.view == reopenedManageView, "the previous selection cannot replace the reopened view");
        require(plugin.getPlayerBedStore().readOwnedPoint(menuViewer.id, selectedRowId) != null,
                "closing before dispatch preserves the selected point");
        click(reopenedManageView, 49);
        require(menuViewer.view == reopenedManageView, "the Close control leaves the view open during the click");
    }

    private void verifyManageClose() {
        require(menuViewer.view.getTopInventory() == menuViewer.idleInventory, "the Close control runs on the next tick");
        probe.getLogger().info("JAVA_MENU_CLICK_PROBE_PASSED");
    }

    private void click(InventoryView view, int slot) {
        var event = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, slot,
                ClickType.LEFT, InventoryAction.PICKUP_ALL);
        menus.onMenuClick(event);
        require(event.isCancelled(), "Java menu click is cancelled");
    }

    private void checkSpawnCodec() {
        var base = new PendingSpawn("Pack:world with spaces:雪", -17.012345678901, 77.25, -0.0, 405.5f, -35.625f);
        require(base.equals(PendingSpawn.decode(base.encode())), "validated format round-trips every field");
        var legacy = PendingSpawn.decode(world.getName() + ":12.25:-4:17.125");
        require(legacy != null && legacy.resolve().equals(new Location(world, 12.25, -4, 17.125)),
                "world-plus-XYZ legacy record defaults both angles to zero");
        var rotated = PendingSpawn.decode(world.getName() + ":12.25:-4:17.125:34.25:-60.5");
        require(rotated != null && rotated.resolve().equals(new Location(world, 12.25, -4, 17.125, 34.25f, -60.5f)),
                "legacy rotated record preserves yaw and pitch");

        for (String invalid : List.of("", "world:1:2", "world:1:2:3:45", "world:1:2:3:45:0:",
                ":1:2:3", "world:NaN:2:3", "world:1:1e309:3", "world:1:2:3:45:Infinity",
                ":1:1:2:3:45:5:", ":1:1:2:3:45:1e39:world", ":2:1:2:3:45:0:world")) {
            require(PendingSpawn.decode(invalid) == null, "rejected malformed spawn " + invalid);
        }
        try {
            PendingSpawn.fromLocation(new Location(world, Double.NaN, 80, 0));
            throw new AssertionError("encoding accepted a non-finite coordinate");
        } catch (IllegalArgumentException expected) {
            // Invalid coordinates cannot be written by the encoder.
        }
    }

    private void checkUnresolvedJoin() {
        plugin.getConfig().set("offline-respawn-point-destroyed-message-delay-ticks", 0L);
        var malformed = new TestPlayer(false);
        malformed.data.set(PluginKeys.spawnLoc(), PersistentDataType.STRING, "world:1:2:NaN");
        verifyJoinNotices(malformed, "invalid");
        require(!malformed.data.has(PluginKeys.spawnLoc()) && malformed.teleports == 0,
                "malformed strings cleared without teleporting");

        var wrongType = new TestPlayer(false);
        wrongType.data.set(PluginKeys.spawnLoc(), PersistentDataType.INTEGER, 42);
        verifyJoinNotices(wrongType, "invalid");
        require(!wrongType.data.has(PluginKeys.spawnLoc()) && wrongType.teleports == 0,
                "wrong-type pending data did not interrupt the join flow");

        unavailablePlayer = new TestPlayer(true);
        unavailableSpawn = new PendingSpawn("pending_spawn_probe", 19.125, 101.25, 7.5, 126.25f, -34.5f);
        String stored = PlayerUtils.writePendingSpawn(unavailablePlayer.player, unavailableSpawn);
        require(unavailableSpawn.equals(PendingSpawn.decode(stored)) && unavailableSpawn.resolve() == null,
                "valid pending state can exist before its world is loaded");
        verifyJoinNotices(unavailablePlayer, "unavailable");
        require(stored.equals(PlayerUtils.readPendingSpawn(unavailablePlayer.player)) && unavailablePlayer.teleports == 0
                && unavailableSpawn.worldName().equals(PlayerUtils.getRespawnWorldName(unavailablePlayer.player)),
                "unavailable spawn remained intact and preserved its world identity");
    }

    private void verifyJoinNotices(TestPlayer client, String recoveryNotice) {
        PlayerUtils.holdRespawnInSky(client.player);
        String notification = "Queued respawn point destruction notice";
        require(plugin.getPlayerBedStore().queuePendingMessage(client.id, notification), "queued join notice");
        require(plugin.getPlayerBedStore().createShareInvite(UUID.randomUUID(), "Sender", client.id, "Recipient",
                pointId, false, System.currentTimeMillis() + 60_000L) != null, "created pending share invite");
        new PlayerJoinListener(plugin).onPlayerJoinEvent(new PlayerJoinEvent(client.player, (Component) null));
        client.assertRestored();
        require(client.messages.contains(notification), "saved-spawn failure did not suppress offline notices");
        require(client.messages.stream().anyMatch(message -> message.contains("pending") && message.contains("request")),
                "saved-spawn failure did not suppress share notifications");
        require(client.messages.stream().anyMatch(message -> message.contains(recoveryNotice)),
                "join distinguished invalid and unavailable destinations");
    }

    private void loadWorldAndRecover() {
        require(Bukkit.getWorld(unavailableSpawn.worldName()) == null && unavailablePlayer.teleports == 0,
                "recovery did not load or guess a destination");
        require(new WorldCreator(unavailableSpawn.worldName()).type(WorldType.FLAT).generateStructures(false)
                .createWorld() != null, "loaded the pending destination's world");
        RespawnMenuHandler.openCommandMenu(unavailablePlayer.player);
    }

    private void checkRecoveryAtConfirmedDestination() {
        require(unavailableSpawn.resolve().equals(unavailablePlayer.location) && unavailablePlayer.teleports == 1
                && !unavailablePlayer.hasPendingSpawn(), "recovered the original destination when its world loaded");

        redirectedPlayer = new TestPlayer(false);
        redirectedPlayer.savePoint(0L);
        var starting = new PlayerRespawnEvent(redirectedPlayer.player, defaultSpawn.clone(),
                false, false, false, RespawnReason.DEATH);
        respawns.onPlayerRespawn(starting);
        require(starting.getRespawnLocation().getY() > defaultSpawn.getY(), "RustBeds proposed a sky hold");
        confirmedDestination = defaultSpawn.clone().add(5.25, 0, 11.625);
        confirmedDestination.setYaw(-35.5f);
        confirmedDestination.setPitch(47.25f);
        starting.setRespawnLocation(confirmedDestination);
        redirectedPlayer.location = confirmedDestination.clone();
        menus.onPostRespawn(new PlayerPostRespawnEvent(redirectedPlayer.player, confirmedDestination.clone(),
                false, false, false, RespawnReason.DEATH));
        require(PendingSpawn.fromLocation(confirmedDestination).equals(
                        PendingSpawn.decode(PlayerUtils.readPendingSpawn(redirectedPlayer.player)))
                && !redirectedPlayer.protectedByMenu(), "Paper's confirmed ground location replaced the proposed fallback");
        redirectedPlayer.quit();
        redirectedPlayer.location = defaultSpawn.clone();
        redirectedPlayer.online = true;
        new PlayerJoinListener(plugin).onPlayerJoinEvent(new PlayerJoinEvent(redirectedPlayer.player, (Component) null));
    }

    private void verifyConfirmedRecovery() {
        require(confirmedDestination.equals(redirectedPlayer.location) && !redirectedPlayer.hasPendingSpawn(),
                "join recovery used the confirmed location and rotation");
        probe.getLogger().info("PENDING_SPAWN_PROBE_PASSED");
    }

    private void checkProtectionRestoration() {
        verifyPreexistingPropertiesAndEffects();
        verifyPartialLegacySnapshot();
        verifyCleanupRetryAndEffectReplacement();
        probe.getLogger().info("RESPAWN_PROTECTION_PROBE_PASSED");
    }

    private void verifyPreexistingPropertiesAndEffects() {
        var client = new TestPlayer(false);
        client.invulnerable = true;
        client.invisible = true;
        client.pickup = false;
        client.allowFlight = true;
        client.flying = true;
        client.gravity = false;
        client.walkSpeed = -0.13f;
        client.flySpeed = 0.23f;
        var hidden = new PotionEffect(PotionEffectType.DARKNESS, 900, 0, true, true, false);
        var darkness = new PotionEffect(PotionEffectType.DARKNESS, 150, 2, false, true, true, hidden);
        var blindness = new PotionEffect(PotionEffectType.BLINDNESS, PotionEffect.INFINITE_DURATION, 0, true, false, true);
        var speed = new PotionEffect(PotionEffectType.SPEED, 300, 1);
        client.effects.put(darkness.getType(), darkness);
        client.effects.put(blindness.getType(), blindness);
        client.effects.put(speed.getType(), speed);

        PlayerUtils.holdRespawnInSky(client.player);
        PlayerUtils.holdRespawnInSky(client.player);
        require(client.walkSpeed == 0.0f && client.protectedByMenu(), "menu held a player with existing abilities");
        require(client.effects.get(PotionEffectType.DARKNESS) == darkness
                && client.effects.get(PotionEffectType.BLINDNESS) == blindness, "existing potion effects continued in place");
        client.flying = false;
        PlayerUtils.undoPropPlayer(client.player);
        require(client.invulnerable && client.invisible && !client.pickup && !client.gravity && client.allowFlight
                && client.flying && client.walkSpeed == -0.13f && client.flySpeed == 0.23f,
                "cleanup restored all captured values including already active flight");
        require(client.effects.get(PotionEffectType.DARKNESS).getHiddenPotionEffect() == hidden
                && client.effects.get(PotionEffectType.BLINDNESS) == blindness
                && client.effects.get(PotionEffectType.SPEED) == speed && client.data.getKeys().isEmpty(),
                "cleanup preserved existing and unrelated effects and cleared its snapshot");

        client.flying = false;
        PlayerUtils.holdRespawnInSky(client.player);
        PlayerUtils.undoPropPlayer(client.player);
        require(client.allowFlight && !client.flying, "permitted flight was restored without making the player fly");
    }

    private void verifyPartialLegacySnapshot() {
        var client = new TestPlayer(false);
        client.invulnerable = true;
        client.invisible = true;
        client.pickup = false;
        client.walkSpeed = 0.37f;
        client.allowFlight = true;
        client.flying = true;
        client.gravity = false;
        var darkness = new PotionEffect(PotionEffectType.DARKNESS, 500, 1, false, false, false);
        client.effects.put(PotionEffectType.DARKNESS, darkness);
        client.data.set(PluginKeys.hasProp(), PersistentDataType.BOOLEAN, true);
        client.data.set(PluginKeys.isInvisible(), PersistentDataType.BOOLEAN, false);
        client.data.set(PluginKeys.allowFly(), PersistentDataType.BOOLEAN, false);
        client.data.set(PluginKeys.respawnMenuGravity(), PersistentDataType.BOOLEAN, true);
        client.data.set(PluginKeys.canPickupItems(), PersistentDataType.STRING, "wrong type");
        client.data.set(PluginKeys.lastWalkSpeed(), PersistentDataType.FLOAT, Float.NaN);
        PlayerUtils.writePendingSpawn(client.player, PendingSpawn.fromLocation(defaultSpawn));

        PlayerUtils.undoPropPlayer(client.player);
        require(!client.invisible && !client.allowFlight && !client.flying && client.gravity,
                "valid legacy values were restored");
        require(client.invulnerable && !client.pickup && client.walkSpeed == 0.37f
                && client.effects.get(PotionEffectType.DARKNESS) == darkness,
                "unknown or invalid legacy values did not clobber current player state");
        require(client.data.getKeys().size() == 1 && client.hasPendingSpawn(),
                "legacy marker cleared while pending spawn remained");

        client.invisible = true;
        PlayerUtils.undoPropPlayer(client.player);
        require(client.invisible, "repeated cleanup did not overwrite later changes");
    }

    private void verifyCleanupRetryAndEffectReplacement() {
        var client = new TestPlayer(false);
        PlayerUtils.holdRespawnInSky(client.player);
        require(client.effects.size() == 2, "a normal player received both menu effects");
        client.blockedEffectRemoval = PotionEffectType.DARKNESS;
        PlayerUtils.undoPropPlayer(client.player);
        require(client.protectedByMenu() && client.effects.size() == 1
                && client.effects.containsKey(PotionEffectType.DARKNESS) && client.gravity && !client.invulnerable,
                "a canceled removal kept the marker and restored the remaining player state");

        client.walkSpeed = 0.4f;
        client.blockedEffectRemoval = null;
        PlayerUtils.undoPropPlayer(client.player);
        require(client.data.getKeys().isEmpty() && client.effects.isEmpty() && client.walkSpeed == 0.4f,
                "retry removed the remaining menu effect without restoring a property again");

        PlayerUtils.setPropPlayer(client.player);
        var replacement = new PotionEffect(PotionEffectType.DARKNESS, 600, 3, true);
        client.effects.put(PotionEffectType.DARKNESS, replacement);
        PlayerUtils.undoPropPlayer(client.player);
        require(client.effects.size() == 1 && client.effects.get(PotionEffectType.DARKNESS) == replacement
                && client.data.getKeys().isEmpty(), "cleanup preserved an effect applied during the menu");

        var nextSession = new TestPlayer(false);
        PlayerUtils.setPropPlayer(nextSession.player);
        nextSession.blockedEffectRemoval = PotionEffectType.DARKNESS;
        PlayerUtils.undoPropPlayer(nextSession.player);
        PlayerUtils.holdRespawnInSky(nextSession.player);
        require(nextSession.invulnerable && nextSession.flying && !nextSession.gravity,
                "an effect awaiting cleanup did not block protection on the next respawn");
        nextSession.blockedEffectRemoval = null;
        PlayerUtils.undoPropPlayer(nextSession.player);
        nextSession.assertRestored();
    }

    private void runStep(ArrayDeque<Step> steps, Consumer<Throwable> finish) {
        try {
            Step step = steps.pollFirst();
            if (step == null) {
                probe.getLogger().info("RESPAWN_SESSION_PROBE_PASSED");
                finish.accept(null);
                return;
            }
            step.action().run();
            Bukkit.getScheduler().runTaskLater(probe, () -> runStep(steps, finish), step.delayAfter());
        } catch (Exception | AssertionError | LinkageError failure) {
            finish.accept(failure);
        }
    }

    private void noSavedPoints() {
        for (TestPlayer client : clients) {
            client.respawn(false);
            require(!client.protectedByMenu() && !client.hasMenu(), "no points means no sky hold or menu");
        }
    }

    private void onlyCoolingPoints() {
        verifyDefaultArrival();
        for (TestPlayer client : clients) {
            client.savePoint(System.currentTimeMillis() + 60_000L);
            client.respawn(false);
        }
    }

    private void startLongDelay() {
        verifyDefaultArrival();
        for (TestPlayer client : clients) {
            client.savePoint(0L);
            client.respawn(true);
            client.assertHeld();
            RespawnMenuHandler.openCommandMenu(client.player);
        }
    }

    private void beforeDisplay() {
        for (TestPlayer client : clients) {
            client.assertHeld();
            require(!client.hasMenu(), "display delay can exceed the selection timeout");
            require(!defaultSpawn.equals(client.location), "timeout did not run before display");
        }
    }

    private void managementAndReopen() {
        previousView = java.view;
        previousForm = forms.currentForm(bedrock.id);
        for (TestPlayer client : clients) {
            require(client.hasMenu(), "respawn UI opened after its configured delay");
            RespawnMenuHandler.openPendingRequestsMenu(client.player);
            RespawnMenuHandler.openManageMenu(client.player, 0);
            AdminBedsMenuHandler.openOwnerMenu(client.player, 0);
            BedMenuInputListener.beginRenamePrompt(client.player, pointId, 0, "Probe point");
            client.assertHeld();
        }
        require(previousView == java.view && previousForm == forms.currentForm(bedrock.id),
                "management entry points did not replace Java or Bedrock respawn UI");
        for (TestPlayer client : clients) {
            RespawnMenuHandler.openCommandMenu(client.player);
        }
    }

    private void verifyViewReplacement() throws Exception {
        require(java.hasMenu() && bedrock.hasMenu()
                && java.view != previousView && forms.currentForm(bedrock.id) != previousForm, "both views reopened");
        menus.onMenuClose(new InventoryCloseEvent(previousView, InventoryCloseEvent.Reason.OPEN_NEW));
        forms.respond(bedrock.id, previousForm, "");
    }

    private void verifyTimeoutAndStartReplacement() {
        for (TestPlayer client : clients) {
            require(client.location.equals(new Location(world, 125.5, 100, 0.5))
                    && !client.hasPendingSpawn() && !client.hasMenu(), "deadline selected the primary point");
            client.assertRestored();
            client.savePoint(0L);
        }
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 0L);
        clients.forEach(client -> client.respawn(true));
    }

    private void replaceDeathSession() throws Exception {
        require(java.hasMenu() && bedrock.hasMenu(), "old session presented both menus");
        previousView = java.view;
        previousForm = forms.currentForm(bedrock.id);
        java.close(InventoryCloseEvent.Reason.PLAYER);
        forms.respond(bedrock.id, previousForm, "");
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 27L);
        plugin.getConfig().set("respawn-menu-timeout-seconds", 3L);
        clients.forEach(client -> client.respawn(true));
        menus.onMenuClose(new InventoryCloseEvent(previousView, InventoryCloseEvent.Reason.DEATH));
    }

    private void verifyOldDeadline() {
        for (TestPlayer client : clients) {
            client.assertHeld();
            require(!client.hasMenu(), "old close and timeout left the new delayed session alone");
        }
    }

    private void quitFromOpenMenus() throws Exception {
        require(java.hasMenu() && bedrock.hasMenu(), "new menus survived callbacks from the old session");
        Form closingForm = forms.currentForm(bedrock.id);
        forms.respond(bedrock.id, closingForm, "");
        clients.forEach(TestPlayer::quit);
        forms.respond(bedrock.id, closingForm, "0");
    }

    private void verifyQuitAndRejoin() {
        for (TestPlayer client : clients) {
            require(!client.hasMenu() && !defaultSpawn.equals(client.location) && client.hasPendingSpawn(),
                    "offline player kept pending spawn and received no stale menu or teleport");
            client.online = true;
            new PlayerJoinListener(plugin).onPlayerJoinEvent(new PlayerJoinEvent(client.player, (Component) null));
        }
    }

    private void startForDisable() {
        startImmediateMenus();
    }

    private void startDelayedQuit() {
        verifyDefaultArrival();
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 20L);
        clients.forEach(client -> client.respawn(true));
    }

    private void quitBeforeDisplay() {
        for (TestPlayer client : clients) {
            require(!client.hasMenu(), "display was still pending at quit");
            client.assertHeld();
            client.quit();
        }
    }

    private void startImmediateMenus() {
        verifyDefaultArrival();
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 0L);
        clients.forEach(client -> client.respawn(true));
    }

    private void closeCurrentMenus() throws Exception {
        require(java.hasMenu() && bedrock.hasMenu(), "current menus were ready to close");
        java.close(InventoryCloseEvent.Reason.PLAYER);
        forms.respond(bedrock.id, forms.currentForm(bedrock.id), "");
    }

    private void startCooldownRefresh() {
        verifyDefaultArrival();
        var coolingBed = RegistrationQuotaProbe.placeBed(world, 118);
        coolingPointId = UUID.randomUUID().toString();
        plugin.getBedBlockStore().bind(world.key(), coolingBed.getX(), coolingBed.getY(), coolingBed.getZ(),
                coolingPointId);
        for (TestPlayer client : clients) {
            var points = plugin.getPlayerBedStore().loadPlayerBeds(client.id);
            points.getPlayerBedData().put(coolingPointId, new BedData(BedData.RespawnPointType.BED, "Cooling bed",
                    Material.RED_BED, "118:100:0", "118.5:100.5625:0.5", world.getName(),
                    System.currentTimeMillis() + 30_000L, false));
            require(plugin.getPlayerBedStore().savePlayerBeds(client.id, points), "saved an active cooldown");
        }
        startImmediateMenus();
    }

    private void expireCooldown() {
        require(java.view.getTopInventory().getItem(1).getType() == Material.CLOCK,
                "Java initially displayed the active cooldown");
        previousForm = forms.currentForm(bedrock.id);
        require(previousForm != null, "Bedrock displayed its initial cooldown form");
        for (TestPlayer client : clients) {
            var points = plugin.getPlayerBedStore().loadPlayerBeds(client.id);
            points.getPlayerBedData().get(coolingPointId).setBedCooldown(0L);
            require(plugin.getPlayerBedStore().savePlayerBeds(client.id, points), "expired the test cooldown");
        }
    }

    private void verifyCooldownRefresh() throws Exception {
        require(java.view.getTopInventory().getItem(1).getType() == Material.RED_BED,
                "Java refreshed the visible slot after cooldown expiry");
        require(forms.currentForm(bedrock.id) == previousForm, "Bedrock kept the same form across a refresh interval");
        java.close(InventoryCloseEvent.Reason.PLAYER);
        var buttons = ((SimpleForm) previousForm).buttons();
        for (int i = 0; i < buttons.size(); i++) {
            if (ChatColor.stripColor(buttons.get(i).text()).startsWith("Cooling bed")) {
                forms.respond(bedrock.id, previousForm, Integer.toString(i));
                return;
            }
        }
        throw new AssertionError("The Bedrock form omitted the cooling bed");
    }

    private void verifyStaleFormSelection() {
        require(bedrock.location.equals(new Location(world, 118.5, 100.5625, 0.5))
                && !bedrock.hasPendingSpawn() && !bedrock.hasMenu(),
                "a stale Bedrock cooldown row was revalidated and accepted after expiry");
        bedrock.assertRestored();
        bedrock.location = defaultSpawn.clone();
    }

    private void failManageDelivery(SendFailure failure) throws Exception {
        require(!deliveryPlayer.hasMenu(), "a previous dismissal left management closed");
        deliveryPlayer.messages.clear();
        forms.failNextSend(deliveryPlayer.id, failure);
        RespawnMenuHandler.openManageMenu(deliveryPlayer.player, 0);
        require(!deliveryPlayer.hasMenu() && deliveryPlayer.view.getTopInventory() == deliveryPlayer.idleInventory,
                "failed management delivery closed the form");
        require(deliveryPlayer.messages.size() == 1 && deliveryPlayer.messages.getFirst().contains("/beds to try again"),
                "failed management delivery shows how to retry");
        Form failed = forms.takeFailedForm(deliveryPlayer.id);
        require(failed instanceof SimpleForm, "the provider retained the failed management form");
        RespawnMenuHandler.openManageMenu(deliveryPlayer.player, 0);
        recoveredManageMenu = forms.currentForm(deliveryPlayer.id);
        require(recoveredManageMenu instanceof SimpleForm && recoveredManageMenu != failed, "management can be retried");
        forms.respond(deliveryPlayer.id, failed, "0");
        forms.respond(deliveryPlayer.id, failed, "");
    }

    private void dismissRecoveredManageMenu() throws Exception {
        require(forms.currentForm(deliveryPlayer.id) == recoveredManageMenu && deliveryPlayer.messages.size() == 1,
                "late management responses left the retry open");
        deliveryPlayer.messages.clear();
        forms.respond(deliveryPlayer.id, recoveredManageMenu, "");
    }

    private void failDeathDelivery(SendFailure failure) {
        require(!deliveryPlayer.hasMenu() && deliveryPlayer.messages.isEmpty(),
                "dismissing management silently closed the form");
        forms.failNextSend(deliveryPlayer.id, failure);
        deliveryPlayer.respawn(true);
        deliveryPlayer.assertHeld();
    }

    private void respondToFailedDeathForm() throws Exception {
        requireDeliveryPlayerAtDefaultSpawn();
        require(deliveryPlayer.messages.equals(List.of(
                        "Could not open the Bedrock respawn menu. Using your default spawn.")),
                "failed death delivery explains the default spawn");
        Form failed = forms.takeFailedForm(deliveryPlayer.id);
        require(failed instanceof SimpleForm, "the provider retained the failed death form");
        teleportsAfterDeliveryFailure = deliveryPlayer.teleports;
        forms.respond(deliveryPlayer.id, failed, "0");
        forms.respond(deliveryPlayer.id, failed, "");
    }

    private void verifyLateDeathResponse() {
        requireDeliveryPlayerAtDefaultSpawn();
        require(deliveryPlayer.teleports == teleportsAfterDeliveryFailure && deliveryPlayer.messages.size() == 1,
                "late death responses did not select the saved point or repeat recovery");
    }

    private void startDismissedDeathMenu() {
        deliveryPlayer.messages.clear();
        deliveryPlayer.respawn(true);
    }

    private void dismissDeathMenu() throws Exception {
        require(deliveryPlayer.hasMenu(), "the death form opens after a new death");
        forms.respond(deliveryPlayer.id, forms.currentForm(deliveryPlayer.id), "");
    }

    private void verifyDismissedDeathMenu() {
        requireDeliveryPlayerAtDefaultSpawn();
        require(deliveryPlayer.messages.isEmpty(), "an ordinary death form dismissal has no delivery error");
        probe.getLogger().info("BEDROCK_MANAGE_DEATH_DELIVERY_PROBE_PASSED");
    }

    private void requireDeliveryPlayerAtDefaultSpawn() {
        deliveryPlayer.assertRestored();
        require(defaultSpawn.equals(deliveryPlayer.location) && !deliveryPlayer.hasPendingSpawn()
                && !deliveryPlayer.hasMenu(), "Bedrock recovery finished at the default spawn");
    }

    private void openSnapshotDetails() throws Exception {
        snapshotViewer = new TestPlayer(true);
        previousDetailsLayout = plugin.getConfig().get("bedrock-details-layout-pack");
        plugin.getConfig().set("bedrock-details-layout-pack", true);
        snapshotAnchor = RegistrationQuotaProbe.placeAnchor(world, 150);
        world.addPluginChunkTicket(150 >> 4, 0, probe);
        world.getBlockAt(151, 100, 0).setType(Material.STONE, false);
        snapshotViewer.location = new Location(world, 151.5, 101, 0.5);
        setSnapshotAnchorCharge(3);
        PlayerUtils.registerRespawnPoint(snapshotViewer.player, snapshotAnchor, BedData.RespawnPointType.ANCHOR);
        snapshotAnchorId = BedsUtils.getRespawnPointUuid(snapshotAnchor);
        require(snapshotAnchorId != null, "registered the snapshot anchor");
        var store = plugin.getPlayerBedStore();
        var points = store.loadPlayerBeds(snapshotViewer.id);
        var savedAnchor = points.getPlayerBedData().get(snapshotAnchorId);
        savedAnchor.setBedName("Snapshot anchor");
        savedAnchor.setPrimary(false);
        var bed = RegistrationQuotaProbe.placeBed(world, 154);
        world.getBlockAt(153, 99, 0).setType(Material.STONE, false);
        String bedId = UUID.randomUUID().toString();
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), bedId);
        points.getPlayerBedData().put(bedId, new BedData(BedData.RespawnPointType.BED, "Snapshot bed",
                Material.WHITE_BED, "154:100:0", "153.5:100.5625:0.5", world.getName(), 0L, true));
        points.getPlayerBedData().put(UUID.randomUUID().toString(),
                new BedData(BedData.RespawnPointType.ANCHOR, "Unloaded anchor", Material.RESPAWN_ANCHOR,
                        UNLOADED_POINT_X + ":100:0", UNLOADED_POINT_X + ":101:0", world.getName(), 0L, false));
        require(store.savePlayerBeds(snapshotViewer.id, points), "saved the Bedrock snapshot fixtures");

        RespawnMenuHandler.openManageMenu(snapshotViewer.player, 0);
        require(snapshotButton("Snapshot bed").image().data().endsWith("bed_red"), "the list used verified bed color");
        require(snapshotButton("Snapshot anchor").image().data().endsWith("side3"), "the list used the observed charge");
        require(snapshotButton("Unloaded anchor").image() == null, "the list omitted an unverified anchor texture");

        setSnapshotAnchorCharge(0);
        store.removeDestroyedPoint(bedId, false);
        var replacement = (Bed) Bukkit.createBlockData(Material.BLUE_BED);
        replacement.setFacing(BlockFace.EAST);
        replacement.setPart(Bed.Part.HEAD);
        bed.setBlockData(replacement, false);
        replacement.setPart(Bed.Part.FOOT);
        bed.getRelative(BlockFace.WEST).setBlockData(replacement, false);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), UUID.randomUUID().toString());
        require(store.savePlayerBeds(snapshotViewer.id, points), "restored stale ownership after bed replacement");
        selectSnapshotButton("Respawn point details");
    }

    private void verifySnapshotDetails() throws Exception {
        var details = snapshotForm();
        require(details.buttons().size() == 1, "details packed only the verified texture into a read-only row");
        var anchor = details.buttons().getFirst();
        require(anchor.text().startsWith("§r§0§r§0§r§0§r") && anchor.image().data().endsWith("side0")
                && anchor.text().contains("Charges: 0/4") && anchor.text().contains("has no charges"),
                "details agreed on the latest charge, texture, and depleted status");
        String content = ChatColor.stripColor(details.content());
        require(content.contains("Snapshot bed") && content.contains("no longer exists")
                && content.contains("Unloaded anchor") && content.contains("cannot be verified")
                && !content.contains("Charges:") && !world.isChunkLoaded(UNLOADED_POINT_X >> 4, 0),
                "replaced and unloaded points were listed without live appearance or chunk loading");
        setSnapshotAnchorCharge(2);
        forms.respond(snapshotViewer.id, details, "");
    }

    private void verifyRebuiltList() throws Exception {
        require(snapshotButton("Snapshot anchor").image().data().endsWith("side2"),
                "back rebuilt the list with the current charge");
        require(snapshotButton("Snapshot bed").image() == null, "back omitted the replacement bed's color");
        selectSnapshotButton("Snapshot anchor");
    }

    private void openAnchorPreviewDetails() throws Exception {
        snapshotButton("Set primary");
        setSnapshotAnchorCharge(4);
        plugin.getConfig().set("bedrock-details-layout-pack", false);
        selectSnapshotButton("Snapshot anchor");
    }

    private void verifyAnchorPreviewDetails() throws Exception {
        var details = snapshotForm();
        require(details.buttons().isEmpty() && details.content().contains("Charges: 4/4"),
                "the individual preview refreshed its charge in the read-only text layout");
        setSnapshotAnchorCharge(1);
        forms.respond(snapshotViewer.id, details, "");
    }

    private void selectStaleAnchorAction() throws Exception {
        require(snapshotButton("Snapshot anchor").image().data().endsWith("side1"),
                "back rebuilt the action screen with the new charge");
        var store = plugin.getPlayerBedStore();
        var stale = store.loadPlayerBeds(snapshotViewer.id);
        store.removeDestroyedPoint(snapshotAnchorId, true);
        snapshotAnchor.setType(Material.AIR, false);
        snapshotAnchor.setType(Material.RESPAWN_ANCHOR, false);
        PlayerUtils.registerRespawnPoint(snapshotViewer.player, snapshotAnchor, BedData.RespawnPointType.ANCHOR);
        String replacement = BedsUtils.getRespawnPointUuid(snapshotAnchor);
        require(replacement != null && !replacement.equals(snapshotAnchorId), "the replacement anchor got its own UUID");
        require(store.savePlayerBeds(snapshotViewer.id, stale), "restored stale ownership after anchor replacement");
        selectSnapshotButton("Set primary");
    }

    private void verifyStaleAnchorAction() throws Exception {
        var point = plugin.getPlayerBedStore().readOwnedPoint(snapshotViewer.id, snapshotAnchorId);
        require(point != null && !point.isPrimary() && forms.currentForm(snapshotViewer.id) == null,
                "selection revalidation rejected the stale primary action");
        RespawnMenuHandler.openManageMenu(snapshotViewer.player, 0);
        require(snapshotButton("Snapshot anchor").image() == null, "a replaced anchor had no live texture");
        forms.respond(snapshotViewer.id, snapshotForm(), "");
        plugin.getConfig().set("bedrock-details-layout-pack", previousDetailsLayout);
        probe.getLogger().info("BEDROCK_POINT_SNAPSHOT_PROBE_PASSED");
    }

    private void setSnapshotAnchorCharge(int charges) {
        var data = (RespawnAnchor) snapshotAnchor.getBlockData();
        data.setCharges(charges);
        snapshotAnchor.setBlockData(data, false);
    }

    private void checkLegacyBedDestination() {
        policyWorld = Bukkit.getWorld("quota_test_remote");
        require(policyWorld != null, "the linked world fixture is loaded");
        var client = new TestPlayer(true);
        client.savePoint(0L);
        Location legacyBed = new Location(world, 125.5, 100, 0.5);
        Location ground = new Location(policyWorld, 60, 101, 8, 113.25f, -19.5f);
        boolean multiverse = Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core");
        World oldServerRespawn = Bukkit.getServer().getRespawnWorld();
        Runnable restoreManager = () -> Bukkit.getServer().setRespawnWorld(oldServerRespawn);
        if (multiverse) {
            restoreManager = MultiverseRespawnFixture.configure(world, ground);
        } else {
            require(policyWorld.setSpawnLocation(ground), "set Paper's rotated per-world spawn");
            Bukkit.getServer().setRespawnWorld(policyWorld);
        }
        try {
            plugin.getConfig().set("denylist", List.of(policyWorld.getName()));
            var denied = legacyBedEvent(client, legacyBed);
            Bukkit.getPluginManager().callEvent(denied);
            require(legacyBed.equals(denied.getRespawnLocation()) && !client.hasPendingSpawn(),
                    "a denied resolved world skips RustBeds staging even though the old bed world is enabled");

            plugin.getConfig().set("denylist", List.of());
            var allowed = legacyBedEvent(client, legacyBed);
            Bukkit.getPluginManager().callEvent(allowed);
            require(PendingSpawn.fromLocation(ground).equals(PendingSpawn.decode(PlayerUtils.readPendingSpawn(client.player)))
                            && allowed.getRespawnLocation().getWorld() == policyWorld
                            && allowed.getRespawnLocation().getY() > ground.getY(),
                    "old vanilla bed uses the intended ground destination and its angles before staging");

            var redirected = legacyBedEvent(client, legacyBed);
            var managerDestination = new Location(world, 152.5, 103, 10.5, 91, 13);
            respawns.captureVanillaBedSpawn(redirected);
            redirected.setRespawnLocation(managerDestination);
            respawns.onPlayerRespawn(redirected);
            require(PendingSpawn.fromLocation(managerDestination)
                            .equals(PendingSpawn.decode(PlayerUtils.readPendingSpawn(client.player))),
                    "an explicit same-world event redirect takes precedence over the legacy-bed fallback");

            plugin.getConfig().set("allowlist", List.of(world.getName()));
            menus.onPostRespawn(new PlayerPostRespawnEvent(client.player, ground, true, false, false,
                    RespawnReason.DEATH));
            require(!client.hasPendingSpawn() && !client.hasMenu() && !client.protectedByMenu(),
                    "a late redirect into a world outside the allowlist leaves no RustBeds session");
        } finally {
            plugin.getConfig().set("allowlist", List.of());
            plugin.getConfig().set("denylist", List.of());
            restoreManager.run();
        }
        probe.getLogger().info("LEGACY_BED_DESTINATION_PROBE_PASSED");
    }

    private PlayerRespawnEvent legacyBedEvent(TestPlayer client, Location legacyBed) {
        return new PlayerRespawnEvent(client.player, legacyBed, true, false, false, RespawnReason.DEATH);
    }

    private static final class MultiverseRespawnFixture {
        private static Runnable configure(World source, Location ground) {
            var worlds = MultiverseCoreApi.get().getWorldManager();
            var origin = worlds.getLoadedWorld(source).get();
            World destination = ground.getWorld();
            var target = worlds.getLoadedWorld(destination).getOrElse(() ->
                    worlds.importWorld(ImportWorldOptions.worldName(destination.getName())).get());
            String oldRespawnWorld = origin.getRespawnWorldName();
            boolean oldBedRespawn = origin.getBedRespawn();
            require(origin.setBedRespawn(true).isSuccess() && origin.setRespawnWorld(target).isSuccess()
                            && target.setSpawnLocation(ground).isSuccess(),
                    "configured Multiverse per-world destination while vanilla bed respawn is enabled");
            return () -> {
                origin.setRespawnWorld(oldRespawnWorld);
                origin.setBedRespawn(oldBedRespawn);
            };
        }
    }

    private void startWorldPolicyMenus() throws Exception {
        savedPolicyConfig = Files.readAllBytes(plugin.getDataFolder().toPath().resolve("config.yml"));
        var bed = RegistrationQuotaProbe.placeBed(policyWorld, 124);
        policyWorld.getBlockAt(125, 99, 0).setType(Material.STONE, false);
        policyWorld.addPluginChunkTicket(125 >> 4, -1, probe);
        policyWorld.addPluginChunkTicket(125 >> 4, 0, probe);
        policyPointId = UUID.randomUUID().toString();
        plugin.getBedBlockStore().bind(policyWorld.key(), bed.getX(), bed.getY(), bed.getZ(), policyPointId);
        for (TestPlayer client : clients) {
            client.savePoint(0L);
            var points = plugin.getPlayerBedStore().loadPlayerBeds(client.id);
            points.getPlayerBedData().put(policyPointId, new BedData(BedData.RespawnPointType.BED, "Linked primary",
                    Material.RED_BED, "124:100:0", "125.5:100:0.5", policyWorld.getName(), 0L, false));
            require(points.setPrimaryBed(policyPointId), "set the linked point as the only primary");
            require(plugin.getPlayerBedStore().savePlayerBeds(client.id, points), "saved linked primary");
        }

        plugin.getConfig().set("link-worlds", false);
        RespawnMenuHandler.openManageMenu(java.player, 0);
        require(!policyPointId.equals(javaRowId(0)), "an enabled remote point is hidden when worlds are unlinked");
        java.close(InventoryCloseEvent.Reason.PLAYER);
        plugin.getConfig().set("link-worlds", true);
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 0L);
        plugin.getConfig().set("respawn-menu-timeout-seconds", 1L);
        clients.forEach(client -> client.respawn(true));
    }

    private String javaRowId(int slot) {
        var item = java.view.getTopInventory().getItem(slot);
        return item == null ? null : item.getItemMeta().getPersistentDataContainer()
                .get(PluginKeys.uuid(), PersistentDataType.STRING);
    }

    private int linkedButton(SimpleForm form) {
        for (int i = 0; i < form.buttons().size(); i++) {
            if (ChatColor.stripColor(form.buttons().get(i).text()).contains("Linked primary")) {
                return i;
            }
        }
        return -1;
    }

    private void reloadWorldPolicy() throws Exception {
        previousView = java.view;
        previousForm = forms.currentForm(bedrock.id);
        int oldButton = linkedButton((SimpleForm) previousForm);
        require(policyPointId.equals(javaRowId(0)) && oldButton >= 0,
                "the linked primary is visible in both menus when allowed");
        click(previousView, 0);
        reloadWorldLists(List.of(world.getName(), policyWorld.getName()),
                List.of(policyWorld.getName().toUpperCase(Locale.ROOT)));
        forms.respond(bedrock.id, previousForm, Integer.toString(oldButton));
        require(!policyPointId.equals(javaRowId(0)) && linkedButton((SimpleForm) forms.currentForm(bedrock.id)) == -1,
                "successful reload removes the denied point from both open menus even when it is allowlisted");
    }

    private void checkStaleWorldChoices() {
        require(java.hasMenu() && bedrock.hasMenu() && java.location.getWorld() == world
                        && bedrock.location.getWorld() == world,
                "stale Java and Bedrock choices did not teleport or close the refreshed menu");
    }

    private void verifyWorldPolicyTimeout() throws Exception {
        verifyDefaultArrival();
        for (TestPlayer client : clients) {
            var primary = plugin.getPlayerBedStore().readOwnedPoint(client.id, policyPointId);
            require(primary != null && primary.isPrimary() && primary.getBedCooldown() == 0L,
                    "timeout skipped the blocked primary and preserved ownership, primary status and cooldown");
        }

        var teleport = AdminBedsMenuHandler.class.getDeclaredMethod("teleportPlayerToBed", Player.class, Player.class,
                OfflinePlayer.class, String.class, Runnable.class);
        teleport.setAccessible(true);
        require((boolean) teleport.invoke(null, java.player, java.player, java.player, policyPointId, (Runnable) () -> {}),
                "explicit admin teleport can bypass world filters");
        var log = plugin.getDataFolder().toPath().resolve("Logs/admin-audit-" + LocalDate.now() + ".log");
        require(java.location.getWorld() == policyWorld
                        && Files.readString(log).contains("TELEPORT POINT (WORLD POLICY BYPASS)"),
                "successful admin bypass lands in the denied world and is marked in the audit log");

        reloadWorldLists(List.of(world.getName()), List.of());
        java.respawn(true);
    }

    private void chooseReenabledPoint() throws Exception {
        require(!policyPointId.equals(javaRowId(0)), "a remote point omitted from the allowlist stays hidden");
        reloadWorldLists(List.of(world.getName(), policyWorld.getName()), List.of());
        require(policyPointId.equals(javaRowId(0)), "the owned primary returned after the world was reenabled");
        click(java.view, 0);
    }

    private void verifyReenabledPoint() throws Exception {
        require(java.location.getWorld() == policyWorld && !java.hasPendingSpawn(),
                "normal selection can use the reenabled linked destination");
        java.location = defaultSpawn.clone();
        Files.write(plugin.getDataFolder().toPath().resolve("config.yml"), savedPolicyConfig);
        probe.getLogger().info("WORLD_POLICY_RESPAWN_PROBE_PASSED");
    }

    private void reloadWorldLists(List<String> allow, List<String> deny) throws Exception {
        var candidate = new org.bukkit.configuration.file.YamlConfiguration();
        candidate.loadFromString(plugin.getConfig().saveToString());
        candidate.set("allowlist", allow);
        candidate.set("denylist", deny);
        candidate.save(plugin.getDataFolder().toPath().resolve("config.yml").toFile());
        plugin.reloadPluginSettings();
    }

    private SimpleForm snapshotForm() {
        require(forms.currentForm(snapshotViewer.id) instanceof SimpleForm, "expected a Bedrock snapshot form");
        return (SimpleForm) forms.currentForm(snapshotViewer.id);
    }

    private ButtonComponent snapshotButton(String name) {
        var form = snapshotForm();
        return form.buttons().stream()
                .filter(button -> ChatColor.stripColor(button.text()).lines().findFirst().orElse("").equals(name))
                .findFirst().orElseThrow(() -> new AssertionError("Missing Bedrock button " + name + " in "
                        + form.title() + " with choices " + form.buttons().stream().map(ButtonComponent::text).toList()));
    }

    private void selectSnapshotButton(String name) throws Exception {
        var form = snapshotForm();
        forms.respond(snapshotViewer.id, form, Integer.toString(form.buttons().indexOf(snapshotButton(name))));
    }

    private void disableWithMenusOpen() {
        require(java.hasMenu() && bedrock.hasMenu(), "both session views were open at disable");
        Bukkit.getPluginManager().disablePlugin(plugin);
        verifyDefaultArrival();
    }

    private void verifyDisabled() {
        require(!plugin.isEnabled(), "actual plugin disable ran");
        verifyDefaultArrival();
    }

    private void verifyDefaultArrival() {
        for (TestPlayer client : clients) {
            require(defaultSpawn.equals(client.location) && !client.hasPendingSpawn() && !client.hasMenu(),
                    "default arrival cleared the pending destination and UI");
            client.assertRestored();
        }
    }

    private final class TestPlayer {
        private final UUID id = UUID.randomUUID();
        private final boolean usesBedrock;
        private final PersistentDataContainer data = world.getPersistentDataContainer().getAdapterContext()
                .newPersistentDataContainer();
        private final HashMap<PotionEffectType, PotionEffect> effects = new HashMap<>();
        private final List<String> messages = new ArrayList<>();
        private final Inventory idleInventory = Bukkit.createInventory(null, 9);
        private final Player player;
        private InventoryView view;
        private Location location = defaultSpawn.clone();
        private boolean online = true;
        private boolean invulnerable;
        private boolean invisible;
        private boolean pickup = true;
        private boolean gravity = true;
        private boolean allowFlight;
        private boolean flying;
        private float walkSpeed = 0.2f;
        private float flySpeed = 0.1f;
        private int teleports;
        private PotionEffectType blockedEffectRemoval;

        private TestPlayer(boolean usesBedrock) {
            this.usesBedrock = usesBedrock;
            player = createPlayer();
            view = createView(idleInventory);
            if (usesBedrock) {
                forms.connect(id);
            }
        }

        private void respawn(boolean skyExpected) {
            var starting = new PlayerRespawnEvent(player, defaultSpawn.clone(), false, false, false, RespawnReason.DEATH);
            respawns.onPlayerRespawn(starting);
            require(!protectedByMenu(), "protection starts after Paper resets the player");
            location = starting.getRespawnLocation().clone();
            require((location.getY() > defaultSpawn.getY()) == skyExpected, "sky requires an available choice");
            menus.onPostRespawn(new PlayerPostRespawnEvent(player, location.clone(),
                    false, false, false, RespawnReason.DEATH));
        }

        private void quit() {
            online = false;
            menus.onQuit(new PlayerQuitEvent(player, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
            assertRestored();
            require(!hasMenu() && hasPendingSpawn(), "quit closed UI and kept pending spawn");
        }

        private void savePoint(long cooldownUntil) {
            var points = new PlayerBedsData();
            points.getPlayerBedData().put(pointId, new BedData(BedData.RespawnPointType.BED, "Probe point",
                    Material.RED_BED, "124:100:0", "125.5:100:0.5", world.getName(), cooldownUntil, false));
            require(plugin.getPlayerBedStore().savePlayerBeds(id, points), "saved test point");
        }

        private void assertHeld() {
            require(protectedByMenu() && invulnerable && invisible && !pickup && !gravity && allowFlight && flying
                    && walkSpeed == 0.0f && effects.containsKey(PotionEffectType.DARKNESS), "post-respawn hold is applied");
            Location attemptedMove = location.clone().add(1, -1, 1);
            attemptedMove.setYaw(80f);
            attemptedMove.setPitch(10f);
            var move = new PlayerMoveEvent(player, location, attemptedMove);
            menus.onSkyRespawnMove(move);
            Location expected = location.clone();
            expected.setYaw(80f);
            expected.setPitch(10f);
            require(expected.equals(move.getTo()), "movement hold permits looking around");
            var toggle = new PlayerToggleFlightEvent(player, false);
            menus.onSkyRespawnFlightToggle(toggle);
            require(toggle.isCancelled(), "sky session prevents disabling flight");
        }

        private void assertRestored() {
            require(!protectedByMenu() && !invulnerable && !invisible && pickup && gravity && !allowFlight && !flying
                    && walkSpeed == 0.2f && effects.isEmpty(), "protection and player properties were restored");
        }

        private boolean protectedByMenu() {
            return data.has(PluginKeys.hasProp(), PersistentDataType.BOOLEAN);
        }

        private boolean hasPendingSpawn() {
            return data.has(PluginKeys.spawnLoc(), PersistentDataType.STRING);
        }

        private boolean hasMenu() {
            return usesBedrock ? forms.currentForm(id) != null
                    : view.getTopInventory().getHolder() instanceof RespawnMenuHolder holder
                            && holder.getViewType() == RespawnMenuHolder.ViewType.RESPAWN_LIST;
        }

        private InventoryView open(Inventory inventory) {
            InventoryView previous = view;
            view = createView(inventory);
            menus.onMenuClose(new InventoryCloseEvent(previous, InventoryCloseEvent.Reason.OPEN_NEW));
            return view;
        }

        private void close(InventoryCloseEvent.Reason reason) {
            InventoryView previous = view;
            view = createView(idleInventory);
            menus.onMenuClose(new InventoryCloseEvent(previous, reason));
        }

        private InventoryView createView(Inventory inventory) {
            return (InventoryView) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {InventoryView.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getTopInventory", "getBottomInventory" -> inventory;
                        case "getInventory" -> inventory;
                        case "getItem" -> inventory.getItem((int) args[0]);
                        case "convertSlot" -> args[0];
                        case "getPlayer" -> player;
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.toString());
                    });
        }

        private Player createPlayer() {
            return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getName" -> usesBedrock ? "BedrockSessionProbe" : "JavaSessionProbe";
                        case "getPlayer" -> proxy;
                        case "getUniqueId" -> id;
                        case "getWorld" -> location.getWorld();
                        case "getLocation" -> location.clone();
                        case "getLastDeathLocation" -> defaultSpawn.clone().add(4, 0, 0);
                        case "getPersistentDataContainer" -> data;
                        case "hasPermission" -> RustBeds.ADMIN_PERMISSION.equals(args[0]);
                        case "getEffectivePermissions" -> Set.of();
                        case "isOnline", "isConnected" -> online;
                        case "isDead" -> false;
                        case "getOpenInventory" -> view;
                        case "openInventory" -> open((Inventory) args[0]);
                        case "closeInventory" -> { close(InventoryCloseEvent.Reason.PLUGIN); yield null; }
                        case "teleport" -> {
                            teleports++;
                            location = ((Location) args[0]).clone();
                            yield true;
                        }
                        case "isInvulnerable" -> invulnerable;
                        case "setInvulnerable" -> { invulnerable = (boolean) args[0]; yield null; }
                        case "isInvisible" -> invisible;
                        case "setInvisible" -> { invisible = (boolean) args[0]; yield null; }
                        case "getCanPickupItems" -> pickup;
                        case "setCanPickupItems" -> { pickup = (boolean) args[0]; yield null; }
                        case "hasGravity" -> gravity;
                        case "setGravity" -> { gravity = (boolean) args[0]; yield null; }
                        case "getAllowFlight" -> allowFlight;
                        case "setAllowFlight" -> {
                            allowFlight = (boolean) args[0];
                            if (!allowFlight) {
                                flying = false;
                            }
                            yield null;
                        }
                        case "isFlying" -> flying;
                        case "setFlying" -> { flying = (boolean) args[0]; yield null; }
                        case "getWalkSpeed" -> walkSpeed;
                        case "setWalkSpeed" -> { walkSpeed = (float) args[0]; yield null; }
                        case "getFlySpeed" -> flySpeed;
                        case "setFlySpeed" -> { flySpeed = (float) args[0]; yield null; }
                        case "getVelocity" -> new Vector();
                        case "getPotionEffect" -> effects.get(args[0]);
                        case "addPotionEffect" -> {
                            var effect = (PotionEffect) args[0];
                            effects.put(effect.getType(), effect);
                            yield true;
                        }
                        case "removePotionEffect" -> {
                            if (args[0] != blockedEffectRemoval) {
                                effects.remove(args[0]);
                            }
                            yield null;
                        }
                        case "sendMessage" -> {
                            if (args[0] instanceof String message) {
                                messages.add(ChatColor.stripColor(message));
                            } else if (args[0] instanceof Component component) {
                                messages.add(PlainTextComponentSerializer.plainText().serialize(component));
                            }
                            yield null;
                        }
                        case "setVelocity", "setFallDistance", "sendActionBar" -> null;
                        default -> throw new UnsupportedOperationException(method.toString());
                    });
        }
    }

    private record Step(long delayAfter, CheckedAction action) {}

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
