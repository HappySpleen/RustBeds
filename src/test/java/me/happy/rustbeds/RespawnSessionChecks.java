package me.happy.rustbeds;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import me.happy.rustbeds.gui.AdminBedsMenuHolder;
import me.happy.rustbeds.gui.BedrockMenus.Delivery;
import me.happy.rustbeds.gui.RespawnMenuHolder;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.BedMenuInputListener;
import me.happy.rustbeds.listeners.PlayerJoinListener;
import me.happy.rustbeds.listeners.PlayerRespawnListener;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.models.ShareInvite;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PendingSpawn;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.PluginKeys;
import me.happy.rustbeds.utils.TeleportUtils;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;
import org.geysermc.cumulus.component.ButtonComponent;
import org.geysermc.cumulus.form.Form;
import org.geysermc.cumulus.form.SimpleForm;
import org.geysermc.cumulus.form.impl.FormDefinitions;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.options.ImportWorldOptions;
import org.mvplugins.multiverse.external.paperlib.PaperLib;
import testsupport.floodgate.FormProbeProvider;
import testsupport.floodgate.FormProbeProvider.SendFailure;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Runs Java inventory and Bedrock form lifecycles using Paper's scheduler and simulated clients. */
final class RespawnSessionChecks {
    private static final int CROSS_WORLD_POINT_X = 16_512;
    private static final int COLD_INVITE_X = 16_384;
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
    private List<TestPlayer> endReturns;
    private TestPlayer cancelledReturn;
    private TestPlayer modeChangePlayer;
    private Location confirmedDestination;
    private InventoryView firstManagePage;
    private InventoryView reopenedManageView;
    private String selectedRowId;
    private TestPlayer snapshotViewer;
    private TestPlayer crossWorldJava;
    private TestPlayer crossWorldBedrock;
    private Block snapshotAnchor;
    private String snapshotAnchorId;
    private Object previousDetailsLayout;
    private final List<ShareInvite> inviteRoster = new ArrayList<>();
    private UUID coldInviteId;
    private String coldInvitePoint;
    private UUID coldInviteSender;
    private Object previousSharing;
    private Object previousExclusive;
    private World policyWorld;
    private String policyPointId;
    private byte[] savedPolicyConfig;
    private Form recoveredManageMenu;
    private int teleportsAfterDeliveryFailure;
    private TestPlayer stalledRespawn;
    private TestPlayer adminTarget;
    private final Location coldSpawn;
    private String adminColdPointId;
    private int adminReturnCount;
    private Form newerAdminForm;
    private Block strawMenuMat;
    private String strawMenuId;
    private TestPlayer strawJava;
    private TestPlayer strawBedrock;
    private TestPlayer strawRetry;
    private TestPlayer staleStrawJava;
    private TestPlayer staleStrawBedrock;
    private Location strawDestination;
    private SimpleForm strawDisplaySnapshot;
    private InventoryDragChecks.PaperMenu strawSleeper;
    private final IdentityHashMap<Player, String> strawMenuActors = new IdentityHashMap<>();
    private final AtomicReference<Throwable> strawCallbackFailure = new AtomicReference<>();
    private StrawContention strawContention;

    private RespawnSessionChecks(JavaPlugin probe, RustBeds plugin, World world) {
        this.probe = probe;
        this.plugin = plugin;
        this.world = world;
        this.forms = (FormProbeProvider) Bukkit.getPluginManager().getPlugin("floodgate");
        respawns = new PlayerRespawnListener(plugin);
        menus = new RespawnMenuHandler(plugin);
        defaultSpawn = new Location(world, 128.5, 101, 8.5, 137.25f, -24.5f);
        coldSpawn = new Location(world, 51_200.5, 101, 8.5, 137.25f, -24.5f);
        java = new TestPlayer(false);
        bedrock = new TestPlayer(true);
        menuViewer = new TestPlayer(false);
        deliveryPlayer = new TestPlayer(true);
        clients = List.of(java, bedrock);
    }

    private void prepareOrdinaryBed() {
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
            checks.prepareOrdinaryBed();
            var steps = new ArrayDeque<>(List.of(
                    new Step(7L, checks::startEndReturns),
                    new Step(1L, checks::verifyEndReturns),
                    new Step(2L, checks::openFirstManagePage),
                    new Step(17L, checks::clickNextManagePage),
                    new Step(2L, checks::renameDisplayedPoint),
                    new Step(4L, checks::verifyOldRefreshSkipped),
                    new Step(17L, checks::clickDisplayedPoint),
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
                    new Step(2L, checks::verifyUnavailableSnapshotActions),
                    new Step(2L, checks::prepareColdCrossWorldMenus),
                    new Step(12L, checks::openColdCrossWorldMenus),
                    new Step(240L, checks::verifyColdCrossWorldMenus),
                    new Step(6L, checks::startUnloadedBedRespawn),
                    new Step(24L, checks::selectUnloadedBed),
                    new Step(2L, checks::verifyUnloadedBedRespawn),
                    new Step(3L, checks::openLoadedInviteRoster),
                    new Step(3L, checks::selectLoadedInvite),
                    new Step(3L, checks::openLoadedInviteDetails),
                    new Step(3L, checks::verifyLoadedInviteDetails),
                    new Step(240L, checks::prepareColdInvite),
                    new Step(3L, checks::openColdInviteList),
                    new Step(3L, checks::dismissColdInvite),
                    new Step(3L, checks::verifyDismissedColdInvite),
                    new Step(3L, checks::selectColdInvite),
                    new Step(260L, checks::invalidateColdInviteSelection),
                    new Step(3L, checks::verifyInvalidatedColdInvite),
                    new Step(110L, checks::acceptColdInvite),
                    new Step(3L, checks::verifyColdInviteAccepted),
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
            steps.add(new Step(5L, checks::startColdRespawn));
            steps.add(new Step(105L, checks::closeForColdTeleport));
            steps.add(new Step(4L, checks::reconcileLatePaperArrival));
            steps.add(new Step(4L, checks::startExceptionalPaperRecovery));
            steps.add(new Step(4L, checks::failPaperRecovery));
            steps.add(new Step(4L, checks::retryPaperRecovery));
            steps.add(new Step(4L, checks::startPaperRecoveryToReplace));
            steps.add(new Step(4L, checks::replacePendingDuringPaperMove));
            steps.add(new Step(4L, checks::startCurrentStaffTeleport));
            steps.add(new Step(105L, checks::verifyCurrentStaffTeleport));
            steps.add(new Step(4L, checks::replaceStaffForm));
            steps.add(new Step(4L, checks::verifyReplacedStaffForm));
            steps.add(new Step(4L, checks::replaceJavaStaffInventory));
            steps.add(new Step(4L, checks::verifyReplacedJavaStaffInventory));
            steps.add(new Step(4L, checks::startForDisable));
            steps.add(new Step(4L, checks::disableWithMenusOpen));
            steps.add(new Step(10L, checks::verifyDisabled));
            checks.runStep(steps, failure -> {
                if (failure == null) {
                    probe.getLogger().info("RESPAWN_SESSION_PROBE_PASSED");
                }
                finish.accept(failure);
            });
        } catch (Exception | AssertionError | LinkageError failure) {
            finish.accept(failure);
        }
    }

    static void runStrawBeds(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        try {
            var config = plugin.getConfig();
            var prior = new HashMap<>(config.getValues(true));
            long priorTime = world.getFullTime();
            var checks = new RespawnSessionChecks(probe, plugin, world);
            var steps = new ArrayDeque<>(List.of(
                    new Step(6L, () -> checks.openStrawRespawnMenus(3, false, 760)),
                    new Step(6L, () -> checks.selectStrawRespawnMenus(3)),
                    new Step(6L, checks::verifyStrawArrivalsAndRetry),
                    new Step(6L, checks::failStrawRespawn),
                    new Step(6L, checks::verifyStrawFallbackAndRetry),
                    new Step(6L, checks::openStaleStrawChoices),
                    new Step(6L, checks::chooseLastStrawUse),
                    new Step(6L, checks::verifyLastSeparateRespawn),
                    new Step(26L, checks::verifyStaleStrawChoicesAndStartTimeout),
                    new Step(6L, checks::verifyStrawPrimaryTimeout),
                    new Step(6L, () -> checks.openStrawRespawnMenus(1, true, 764)),
                    new Step(6L, checks::openJointBedrockDetails),
                    new Step(6L, checks::chooseLastJointUse),
                    new Step(6L, checks::verifyLastStrawUse),
                    new Step(6L, () -> checks.openStrawRespawnMenus(-1, false, 762)),
                    new Step(6L, () -> checks.selectStrawRespawnMenus(-1)),
                    new Step(6L, checks::verifyUnlimitedStrawArrivals),
                    new Step(6L, checks::verifyUnlimitedStrawCooldown),
                    new Step(24L, checks::prepareUnloadedStraw),
                    new Step(6L, checks::startUnloadedStrawRespawn),
                    new Step(24L, checks::selectUnloadedStraw),
                    new Step(2L, checks::verifyUnloadedStrawRespawn),
                    new Step(4L, () -> checks.openStrawMenus(1, false, 868, false)),
                    new Step(4L, checks::openSharedDisplayDetails),
                    new Step(24L, checks::spendSharedDisplayUse),
                    new Step(4L, checks::verifySharedDisplayRefresh),
                    new Step(4L, checks::selectSharedDisplayRow),
                    new Step(4L, checks::openSharedDisplayPreview),
                    new Step(24L, checks::unloadSharedDisplayMat),
                    new Step(4L, checks::verifyColdStrawDisplay)));
            boolean multiverse = Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core");
            if (multiverse) {
                steps.addAll(List.of(
                        new Step(6L, () -> checks.openStrawContention("sleep-first", "joint", 1, 784)),
                        new Step(6L, () -> checks.selectDuringSleep(checks.defaultSpawn)),
                        new Step(6L, checks::injectUnexpectedStrawMove),
                        new Step(6L, checks::completeSleepBeforeArrival),
                        new Step(6L, checks::verifySleepFirst),
                        new Step(6L, () -> checks.openStrawContention("respawn-first", "joint", 1, 788)),
                        new Step(6L, checks::selectForContestedRespawn),
                        new Step(105L, checks::verifyJointRespawnHasPriority),
                        new Step(6L, checks::verifyLateStrawArrival),
                        new Step(6L, () -> checks.openStrawContention("terminal-failure", "joint", 1, 792)),
                        new Step(6L, checks::selectForContestedRespawn),
                        new Step(6L, checks::failContestedRespawn),
                        new Step(6L, checks::verifyCancelledAndEarlySleep),
                        new Step(6L, checks::finishSleepAfterEarlyWake),
                        new Step(6L, checks::verifyDisconnectedSleep),
                        new Step(6L, () -> checks.openStrawContention("separate", "separate", 1, 796)),
                        new Step(6L, () -> checks.selectDuringSleep(checks.strawDestination)),
                        new Step(6L, checks::completeSleepBeforeArrival),
                        new Step(6L, checks::verifySeparateSleepBeforeArrival),
                        new Step(6L, () -> checks.openStrawContention("unlimited", "joint", -1, 800)),
                        new Step(6L, checks::selectUnlimitedBypass),
                        new Step(6L, checks::completeSleepBeforeArrival),
                        new Step(6L, checks::verifyUnlimitedContention),
                        new Step(6L, () -> checks.openStrawContention("quit", "joint", 1, 804)),
                        new Step(6L, checks::selectForContestedRespawn),
                        new Step(6L, checks::verifyLateStrawResultAfterQuit),
                        new Step(6L, checks::verifyRetriedSleep),
                        new Step(6L, () -> checks.openStrawContention("stale-result", "joint", 1, 808)),
                        new Step(6L, checks::selectForContestedRespawn),
                        new Step(6L, checks::verifyStaleStrawSession),
                        new Step(6L, checks::verifyRetriedSleep),
                        new Step(6L, () -> checks.openStrawContention("replacement", "joint", 1, 812)),
                        new Step(6L, checks::selectForContestedRespawn),
                        new Step(6L, checks::replaceMatDuringMove)));
            }
            checks.runStep(steps, failure -> {
                failure = checks.cleanUpStrawContention(failure);
                try {
                    prior.forEach((path, value) -> {
                        if (!(value instanceof org.bukkit.configuration.ConfigurationSection)) {
                            plugin.getConfig().set(path, value);
                        }
                    });
                    world.setFullTime(priorTime);
                } catch (RuntimeException | AssertionError | LinkageError cleanupFailure) {
                    failure = recordCleanupFailure(failure, cleanupFailure);
                }
                if (failure == null) {
                    if (multiverse) {
                        probe.getLogger().info("STRAW_BED_CONTENTION_PROBE_PASSED");
                    }
                    probe.getLogger().info("STRAW_BED_MENU_PROBE_PASSED");
                }
                finish.accept(failure);
            });
        } catch (Exception | AssertionError | LinkageError failure) {
            finish.accept(failure);
        }
    }

    private void openFirstManagePage() {
        for (int chunkZ = 0; chunkZ < 3; chunkZ++) {
            world.addPluginChunkTicket(1024 >> 4, chunkZ, probe);
        }
        var points = new PlayerBedsData();
        for (int index = 0; index < 46; index++) {
            points.getPlayerBedData().put(UUID.randomUUID().toString(),
                    new BedData(BedData.RespawnPointType.ANCHOR, "Page fixture " + index, Material.RESPAWN_ANCHOR,
                            "1024:100:" + index, "1025:100:" + index, world.getName(), 0L, false));
        }
        require(plugin.getPlayerBedStore().savePlayerBeds(menuViewer.id, points), "saved points for a two-page menu");
        RespawnMenuHandler.openManageMenu(menuViewer.player, 0);
        firstManagePage = menuViewer.view;
    }

    private void clickNextManagePage() {
        click(firstManagePage, 47);
        click(firstManagePage, 53);
        click(firstManagePage, 53);
        click(firstManagePage, 49);
        require(menuViewer.view == firstManagePage, "rapid clicks leave the original view open during the transaction");
    }

    private void renameDisplayedPoint() throws Exception {
        InventoryView secondPage = menuViewer.view;
        var holder = (RespawnMenuHolder) secondPage.getTopInventory().getHolder();
        require(secondPage != firstManagePage && holder.getPage() == 1, "only the first page transition ran");
        selectedRowId = secondPage.getTopInventory().getItem(0).getItemMeta().getPersistentDataContainer()
                .get(PluginKeys.uuid(), PersistentDataType.STRING);
        require(selectedRowId != null
                        && plugin.getPlayerBedStore().renameOwnedPoint(menuViewer.id, selectedRowId, "Renamed fixture") != null,
                "changed the second page's row after the fresh page opened");
    }

    private void verifyOldRefreshSkipped() {
        require(!displayedPointWasRenamed(), "the prior page's refresh did not poll the newly opened page");
    }

    private boolean displayedPointWasRenamed() {
        return menuViewer.view.getTopInventory().getItem(0).getItemMeta().getDisplayName().contains("Renamed fixture");
    }

    private void clickDisplayedPoint() {
        require(displayedPointWasRenamed(), "the new page refreshed after its own 20-tick interval");
        InventoryView secondPage = menuViewer.view;
        var top = secondPage.getTopInventory();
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
        for (int chunkZ = 0; chunkZ < 3; chunkZ++) {
            world.removePluginChunkTicket(1024 >> 4, chunkZ, probe);
        }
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

        var moved = new TestPlayer(false);
        moved.savePoint(0L);
        moved.respawn(true);
        moved.assertShield(true);
        moved.location = unavailableSpawn.resolve();
        menus.onWorldChange(new org.bukkit.event.player.PlayerChangedWorldEvent(moved.player, world));
        moved.assertRestored();
        require(!moved.hasPendingSpawn(), "an external world move ended the hold");

        modeChangePlayer = new TestPlayer(false);
        modeChangePlayer.savePoint(0L);
        modeChangePlayer.abilityImmunity = true;
        modeChangePlayer.respawn(true);
        modeChangePlayer.assertHeld();
        menus.onModeChange(new org.bukkit.event.player.PlayerGameModeChangeEvent(
                modeChangePlayer.player, org.bukkit.GameMode.SURVIVAL));
        modeChangePlayer.abilityImmunity = false;
        modeChangePlayer.allowFlight = false;
        modeChangePlayer.flying = false;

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

    private void startEndReturns() {
        World end = Bukkit.getWorlds().stream()
                .filter(candidate -> candidate.getEnvironment() == World.Environment.THE_END)
                .findFirst().orElseThrow();
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 0L);
        cancelledReturn = new TestPlayer(false);
        endReturns = List.of(new TestPlayer(false), new TestPlayer(true), cancelledReturn);
        for (TestPlayer client : endReturns) {
            client.savePoint(0L);
            client.location = end.getSpawnLocation();
            var event = new PlayerRespawnEvent(client.player, defaultSpawn.clone(),
                    false, false, false, RespawnReason.END_PORTAL);
            respawns.onPlayerRespawn(event);
            if (client == cancelledReturn) {
                continue;
            }
            client.location = event.getRespawnLocation().clone();
            menus.onWorldChange(new org.bukkit.event.player.PlayerChangedWorldEvent(client.player, end));
            client.assertHeld();
        }
    }

    private void verifyEndReturns() {
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 35L);
        for (TestPlayer client : endReturns) {
            if (client == cancelledReturn) {
                require(!client.hasPendingSpawn() && !client.hasMenu(), "cancelled End return cleared pending spawn");
                client.assertRestored();
            } else {
                require(client.hasMenu(), "End portal opened choices without a post-respawn event");
                client.quit();
            }
        }
        probe.getLogger().info("END_RETURN_PROBE_PASSED");
    }

    private void verifyConfirmedRecovery() {
        modeChangePlayer.assertRestored();
        require(!modeChangePlayer.abilityImmunity && defaultSpawn.equals(modeChangePlayer.location),
                "switching to Survival landed safely without either immunity flag");
        require(confirmedDestination.equals(redirectedPlayer.location) && !redirectedPlayer.hasPendingSpawn(),
                "join recovery used the confirmed location and rotation");
        probe.getLogger().info("PENDING_SPAWN_PROBE_PASSED");
    }

    private void checkProtectionRestoration() {
        verifyImmunityOwnership();
        verifyPreexistingPropertiesAndEffects();
        verifyPartialLegacySnapshot();
        verifyCleanupRetryAndEffectReplacement();
        probe.getLogger().info("RESPAWN_PROTECTION_PROBE_PASSED");
    }

    private void verifyImmunityOwnership() {
        var client = new TestPlayer(false);
        client.abilityImmunity = true;
        PlayerUtils.holdRespawnInSky(client.player);
        PlayerUtils.setPropPlayer(client.player);
        require(!client.invulnerable && !client.data.has(PluginKeys.respawnMenuInvulnerability()),
                "a save mid-hold cannot contain RustBeds entity immunity");
        client.abilityImmunity = false;
        PlayerUtils.undoPropPlayer(client.player);
        require(!client.invulnerable && !client.abilityImmunity, "Survival has neither immunity flag");
        for (boolean original : List.of(true, false)) {
            client.invulnerable = original;
            PlayerUtils.setPropPlayer(client.player);
            client.invulnerable = !original;
            PlayerUtils.undoPropPlayer(client.player);
            require(client.invulnerable != original, "external changes survive cleanup");
            client.data.set(PluginKeys.hasProp(), PersistentDataType.BOOLEAN, true);
            client.data.set(PluginKeys.respawnMenuInvulnerability(), PersistentDataType.BOOLEAN, original);
            PlayerUtils.undoPropPlayer(client.player);
            require(!client.invulnerable && client.data.getKeys().isEmpty(), "legacy interrupted hold recovered");
        }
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
        require(!nextSession.invulnerable && nextSession.flying && !nextSession.gravity,
                "an effect awaiting cleanup did not block protection on the next respawn");
        nextSession.blockedEffectRemoval = null;
        PlayerUtils.undoPropPlayer(nextSession.player);
        nextSession.assertRestored();
    }

    private void runStep(ArrayDeque<Step> steps, Consumer<Throwable> finish) {
        Throwable callbackFailure = strawCallbackFailure.get();
        if (callbackFailure != null) {
            finish.accept(callbackFailure);
            return;
        }
        try {
            Step step = steps.pollFirst();
            if (step == null) {
                finish.accept(null);
                return;
            }
            step.action().run();
            Bukkit.getScheduler().runTaskLater(probe, () -> runStep(steps, finish), step.delayAfter());
        } catch (Exception | AssertionError | LinkageError failure) {
            strawCallbackFailure.compareAndSet(null, failure);
            finish.accept(strawCallbackFailure.get());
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
        require(store.savePlayerBeds(snapshotViewer.id, points), "saved the Bedrock snapshot fixtures");

        RespawnMenuHandler.openManageMenu(snapshotViewer.player, 0);
        require(snapshotButton("Snapshot bed").image().data().endsWith("bed_red"), "the list used verified bed color");
        require(snapshotButton("Snapshot anchor").image().data().endsWith("side3"), "the list used the observed charge");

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
                && !content.contains("Charges:"), "the replaced bed was listed without a live texture");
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
        selectSnapshotButton("Snapshot anchor");
    }

    private void verifyUnavailableSnapshotActions() throws Exception {
        snapshotButton("Rename point");
        snapshotButton("Remove point");
        forms.respond(snapshotViewer.id, snapshotForm(), "");
        plugin.getConfig().set("bedrock-details-layout-pack", previousDetailsLayout);
        probe.getLogger().info("BEDROCK_POINT_SNAPSHOT_PROBE_PASSED");
    }

    private void openLoadedInviteRoster() throws Exception {
        snapshotViewer = new TestPlayer(true);
        previousSharing = plugin.getConfig().get("bed-sharing");
        previousExclusive = plugin.getConfig().get("exclusive-bed");
        previousDetailsLayout = plugin.getConfig().get("bedrock-details-layout-pack");
        plugin.getConfig().set("bed-sharing", true);
        plugin.getConfig().set("exclusive-bed", false);
        plugin.getConfig().set("bedrock-details-layout-pack", false);
        setSnapshotAnchorCharge(2);
        String loadedPoint = BedsUtils.getRespawnPointUuid(snapshotAnchor);
        require(loadedPoint != null, "a loaded anchor is available for invitation list checks");
        var points = new PlayerBedsData();
        points.getPlayerBedData().put(loadedPoint, new BedData(BedData.RespawnPointType.ANCHOR, "Invited anchor",
                Material.RESPAWN_ANCHOR, "150:100:0", "151.5:101:0.5", world.getName(), 0L, true));
        var store = plugin.getPlayerBedStore();
        for (int index = 49; index >= 0; index--) {
            UUID sender = UUID.randomUUID();
            require(store.savePlayerBeds(sender, points), "saved a loaded invitation source");
            var invite = store.createShareInvite(sender, "Roster %02d".formatted(index), snapshotViewer.id,
                    "Request viewer", loadedPoint, false, System.currentTimeMillis() + 180_000L);
            require(invite != null, "saved a roster invitation");
            inviteRoster.add(invite);
        }
        try (var owned = new RespawnMenuBudgetChecks.ReadCounter(store);
                var registry = new RespawnMenuBudgetChecks.ReadCounter(plugin.getRespawnAnchorStore())) {
            RespawnMenuHandler.openPendingRequestsMenu(snapshotViewer.player);
            var rows = snapshotForm().buttons().stream()
                    .filter(button -> ChatColor.stripColor(button.text()).startsWith("From Roster ")).toList();
            require(rows.size() == 45 && rows.getFirst() == snapshotButton("From Roster 00")
                            && rows.getLast() == snapshotButton("From Roster 44")
                            && rows.stream().allMatch(button -> button.image() == null),
                    "ordered invitation rows omit source-point textures even when the source is loaded");
            require(owned.count == 1 && owned.selectedReads == 0 && registry.count == 0,
                    "opening the Bedrock requests page read invitations without reading or inspecting source points");
            int currentReads = owned.count;
            owned.count = 0;
            var getEntry = RespawnMenuHandler.class.getDeclaredMethod("getInviteBedEntry", ShareInvite.class);
            getEntry.setAccessible(true);
            store.getPendingShareInvites(snapshotViewer.id);
            for (ShareInvite invite : inviteRoster.subList(5, 50)) {
                require(getEntry.invoke(null, invite) != null, "the previous per-row projection read a source");
            }
            require(owned.count == 46 && owned.selectedReads == 45 && registry.count == 45,
                    "measured the previous loaded request page projection");
            probe.getLogger().info("BEDROCK_INVITE_ROSTER_BUDGET=50 requests, 45 visible, "
                    + owned.count + " -> " + currentReads + " SQLite reads, " + registry.count + " -> 0 registry reads");
        }
        selectSnapshotButton("Next page");
    }

    private void selectLoadedInvite() throws Exception {
        require(snapshotButton("From Roster 45").image() == null && snapshotButton("From Roster 49").image() == null,
                "the second invitation page retained its order and neutral rows");
        setSnapshotAnchorCharge(4);
        selectSnapshotButton("From Roster 49");
    }

    private void openLoadedInviteDetails() throws Exception {
        require(snapshotButton("Shared respawn point").image().data().endsWith("side4"),
                "selecting a request reads the current anchor charge and texture");
        snapshotButton("Accept");
        snapshotButton("Deny");
        selectSnapshotButton("Shared respawn point");
    }

    private void verifyLoadedInviteDetails() throws Exception {
        var details = snapshotForm();
        require(details.buttons().isEmpty() && details.content().contains("Charges: 4/4")
                        && details.content().contains("Roster 49"),
                "selected invitation details include current charges and the sender");
        var store = plugin.getPlayerBedStore();
        for (ShareInvite invite : inviteRoster) {
            require(store.deleteShareInvite(invite.inviteId(), snapshotViewer.id)
                            && store.savePlayerBeds(invite.senderId(), null),
                    "removed the invitation budget fixture");
        }
        forms.respond(snapshotViewer.id, details, "");
        plugin.getConfig().set("bed-sharing", previousSharing);
        plugin.getConfig().set("exclusive-bed", previousExclusive);
        plugin.getConfig().set("bedrock-details-layout-pack", previousDetailsLayout);
    }

    private void prepareColdInvite() throws Exception {
        snapshotViewer = new TestPlayer(true);
        previousSharing = plugin.getConfig().get("bed-sharing");
        previousExclusive = plugin.getConfig().get("exclusive-bed");
        plugin.getConfig().set("bed-sharing", true);
        plugin.getConfig().set("exclusive-bed", false);
        coldInviteSender = UUID.randomUUID();
        coldInvitePoint = UUID.randomUUID().toString();
        for (int x = COLD_INVITE_X - 1; x <= COLD_INVITE_X; x++) {
            world.getBlockAt(x, 99, 0).setType(Material.STONE, false);
        }
        world.getBlockAt(COLD_INVITE_X + 1, 100, 0).setType(Material.STONE, false);
        var bed = RegistrationQuotaProbe.placeBed(world, COLD_INVITE_X);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), coldInvitePoint);
        var saved = new PlayerBedsData();
        saved.getPlayerBedData().put(coldInvitePoint, new BedData(BedData.RespawnPointType.BED, "Cross-border bed",
                Material.WHITE_BED, COLD_INVITE_X + ":100:0", (COLD_INVITE_X + 1.5) + ":101:0.5",
                world.getName(), 0L, true));
        var store = plugin.getPlayerBedStore();
        require(store.savePlayerBeds(coldInviteSender, saved), "saved the cold invite source");
        var invite = store.createShareInvite(coldInviteSender, "Cold sender", snapshotViewer.id, "Cold recipient",
                coldInvitePoint, false, System.currentTimeMillis() + 180_000);
        require(invite != null, "created a share invite for the cold source");
        coldInviteId = invite.inviteId();
        world.unloadChunkRequest(COLD_INVITE_X >> 4, 0);
        world.unloadChunkRequest((COLD_INVITE_X - 1) >> 4, 0);
    }

    private void openColdInviteList() throws Exception {
        RespawnMenuHandler.openPendingRequestsMenu(snapshotViewer.player);
        selectColdInvite();
    }

    private void prepareColdCrossWorldMenus() throws Exception {
        var nether = Bukkit.getWorlds().stream()
                .filter(candidate -> candidate.getEnvironment() == World.Environment.NETHER)
                .findFirst().orElseThrow();
        var store = plugin.getPlayerBedStore();
        int x = CROSS_WORLD_POINT_X;
        // The bed crosses a chunk edge. Give its preferred landing column room inside the head chunk.
        for (int bedX = x - 1; bedX <= x; bedX++) {
            world.getBlockAt(bedX, 99, 0).setType(Material.STONE, false);
        }
        world.getBlockAt(x + 1, 100, 1).setType(Material.STONE, false);
        for (int y = 101; y <= 104; y++) {
            world.getBlockAt(x + 1, y, 1).setType(Material.AIR, false);
        }
        var bed = RegistrationQuotaProbe.placeBed(world, x);
        String bedId = UUID.randomUUID().toString();
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), bedId);
        var saved = new PlayerBedsData();
        saved.getPlayerBedData().put(bedId, new BedData(BedData.RespawnPointType.BED, "Cross-world bed",
                Material.WHITE_BED, x + ":100:0", (x + 1.5) + ":101:1.5", world.getName(), 0L, true));

        var anchor = world.getBlockAt(x + 8, 100, 8);
        var anchorData = (RespawnAnchor) Bukkit.createBlockData(Material.RESPAWN_ANCHOR);
        anchorData.setCharges(3);
        anchor.setBlockData(anchorData, false);
        var owner = new TestPlayer(false);
        owner.location = anchor.getLocation().add(1, 1, 0);
        PlayerUtils.registerRespawnPoint(owner.player, anchor, BedData.RespawnPointType.ANCHOR);
        String anchorId = BedsUtils.getRespawnPointUuid(anchor);
        require(anchorId != null, "registered a charged Overworld anchor");
        saved.getPlayerBedData().put(anchorId, new BedData(BedData.RespawnPointType.ANCHOR, "Cross-world anchor",
                Material.RESPAWN_ANCHOR, (x + 8) + ":100:8", (x + 8.5) + ":101:8.5", world.getName(), 0L, false));

        crossWorldJava = new TestPlayer(false);
        crossWorldBedrock = new TestPlayer(true);
        for (var viewer : List.of(crossWorldJava, crossWorldBedrock)) {
            viewer.location = nether.getSpawnLocation();
            require(store.savePlayerBeds(viewer.id, saved), "saved linked Overworld respawn points");
        }
        world.unloadChunkRequest(x >> 4, 0);
        world.unloadChunkRequest((x - 1) >> 4, 0);
    }

    private void openColdCrossWorldMenus() {
        require(!world.isChunkLoaded(CROSS_WORLD_POINT_X >> 4, 0)
                && !world.isChunkLoaded((CROSS_WORLD_POINT_X - 1) >> 4, 0),
                "the Overworld bed and anchor chunks started unloaded");
        RespawnMenuHandler.openCommandMenu(crossWorldJava.player);
        RespawnMenuHandler.openCommandMenu(crossWorldBedrock.player);
    }

    private void verifyColdCrossWorldMenus() {
        var inventory = crossWorldJava.view.getTopInventory();
        var bed = inventory.getItem(0);
        var anchor = inventory.getItem(1);
        require(bed != null && bed.getType() == Material.RED_BED, "Java displayed the actual unloaded bed color");
        require(anchor != null && anchor.getType() == Material.RESPAWN_ANCHOR && anchor.getAmount() == 3,
                "Java displayed the remote anchor with all three current charges as the stack count");

        require(forms.currentForm(crossWorldBedrock.id) instanceof SimpleForm, "/beds opened the linked Bedrock list");
        var form = (SimpleForm) forms.currentForm(crossWorldBedrock.id);
        String payload = FormDefinitions.instance().codecFor(form).jsonData(form);
        List<String> labels = new ArrayList<>();
        for (var button : new Gson().fromJson(payload, JsonObject.class).getAsJsonArray("buttons")) {
            labels.add(button.getAsJsonObject().get("text").getAsString());
        }
        String bedStatus = bed.getItemMeta().getPersistentDataContainer()
                .get(PluginKeys.menuStatus(), PersistentDataType.STRING);
        var bedButton = form.buttons().get(0);
        var anchorButton = form.buttons().get(1);
        require(bedButton.image() != null && bedButton.image().data().endsWith("bed_red"),
                "Bedrock displayed the actual unloaded bed color");
        require(anchorButton.image() != null && anchorButton.image().data().endsWith("side3")
                        && labels.get(1).contains("\nCharges: 3/4"),
                "Bedrock displayed the matching remote anchor texture and charge count: " + payload);
        require(labels.contains("Close menu\nClose the beds management menu."),
                "Bedrock retained the exact multiline Close label: " + payload);
        require("AVAILABLE".equals(bedStatus), "Java bed status was " + bedStatus + ": " + payload);
        require(labels.getFirst().contains("\nClick to manage this saved respawn point."),
                "Bedrock retained the multiline management label for the ready bed: " + payload);
        require(labels.stream().allMatch(label -> label.equals(ChatColor.stripColor(label))),
                "Bedrock management choices use native button text colors: " + payload);
        for (var viewer : List.of(crossWorldJava, crossWorldBedrock)) {
            menus.onQuit(new PlayerQuitEvent(viewer.player, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        }
        probe.getLogger().info("BEDROCK_CROSS_WORLD_MENU_PROBE_PASSED");
    }

    private void startUnloadedBedRespawn() {
        require(!world.isChunkLoaded(CROSS_WORLD_POINT_X >> 4, 0)
                        && !world.isChunkLoaded((CROSS_WORLD_POINT_X - 1) >> 4, 0),
                "both halves unloaded before the death menu");
        var store = plugin.getPlayerBedStore();
        var points = store.loadPlayerBeds(crossWorldJava.id);
        points.getPlayerBedData().values().forEach(point -> point.setPrimary(point.isRespawnAnchor()));
        require(store.savePlayerBeds(crossWorldJava.id, points), "set the anchor as primary so timeout cannot select the bed");
        crossWorldJava.location = defaultSpawn.clone();
        crossWorldJava.respawn(false);
    }

    private void selectUnloadedBed() {
        require(crossWorldJava.hasMenu() && crossWorldJava.view.getTopInventory().getItem(1).getType() == Material.RED_BED
                        && "AVAILABLE".equals(crossWorldJava.view.getTopInventory().getItem(1).getItemMeta()
                                .getPersistentDataContainer().get(PluginKeys.menuStatus(), PersistentDataType.STRING)),
                "death menu verified both halves and showed the live color before selection");
        click(crossWorldJava.view, 1);
    }

    private void verifyUnloadedBedRespawn() {
        require(crossWorldJava.location.getBlockX() == CROSS_WORLD_POINT_X + 1 && !crossWorldJava.hasPendingSpawn(),
                "expected cross-chunk landing, got " + crossWorldJava.location + ", pending="
                        + crossWorldJava.hasPendingSpawn() + ", menu=" + crossWorldJava.hasMenu()
                        + ", moves=" + crossWorldJava.teleports + ", messages=" + crossWorldJava.messages);
        probe.getLogger().info("UNLOADED_BED_RESPAWN_PROBE_PASSED");
    }

    private void selectColdInvite() throws Exception {
        require(snapshotButton("From Cold sender").image() == null && inviteChunksAreCold(),
                "cold invite list omitted the stored color and left both bed chunks unloaded");
        selectSnapshotButton("From Cold sender");
    }

    private void dismissColdInvite() throws Exception {
        require(snapshotButton("Shared respawn point").image() == null && inviteChunksAreCold(),
                "cold invite preview was neutral and did not request terrain");
        snapshotButton("Accept");
        snapshotButton("Deny");
        snapshotButton("Back to points");
        forms.respond(snapshotViewer.id, snapshotForm(), "");
    }

    private void verifyDismissedColdInvite() {
        require(inviteChunksAreCold() && plugin.getPlayerBedStore().getShareInvite(coldInviteId) != null,
                "dismissing the cold preview left both chunks unloaded and the invite pending");
        RespawnMenuHandler.openPendingRequestsMenu(snapshotViewer.player);
    }

    private void invalidateColdInviteSelection() throws Exception {
        selectSnapshotButton("Accept");
        // Run after the form callback starts the request, before the asynchronous continuation.
        Bukkit.getScheduler().runTask(probe, () -> RespawnMenuHandler.openPendingRequestsMenu(snapshotViewer.player));
    }

    private void verifyInvalidatedColdInvite() throws Exception {
        var store = plugin.getPlayerBedStore();
        require(store.getShareInvite(coldInviteId) != null
                        && store.readOwnedPoint(snapshotViewer.id, coldInvitePoint) == null,
                "replacing a form prevented its cold acceptance from changing ownership");
        openColdInviteList();
    }

    private void acceptColdInvite() throws Exception {
        require(inviteChunksAreCold() && snapshotButton("Shared respawn point").image() == null,
                "the reopened invite still had an unverified preview");
        selectSnapshotButton("Accept");
    }

    private void verifyColdInviteAccepted() throws Exception {
        var store = plugin.getPlayerBedStore();
        require(store.getShareInvite(coldInviteId) == null && store.readOwnedPoint(snapshotViewer.id, coldInvitePoint) != null,
                "Bedrock acceptance loaded both bed halves and committed the selected share: "
                        + snapshotViewer.messages);
        snapshotButton("Bed 1");
        forms.respond(snapshotViewer.id, snapshotForm(), "");
        plugin.getConfig().set("bed-sharing", previousSharing);
        plugin.getConfig().set("exclusive-bed", previousExclusive);
    }

    private boolean inviteChunksAreCold() {
        return !world.isChunkLoaded(COLD_INVITE_X >> 4, 0)
                && !world.isChunkLoaded((COLD_INVITE_X - 1) >> 4, 0);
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
        AuditLogChecks.awaitWrites();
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

    private void openStrawRespawnMenus(int respawnUses, boolean joint, int x) throws Exception {
        openStrawMenus(respawnUses, joint, x, true);
    }

    private void openStrawMenus(int respawnUses, boolean joint, int x, boolean respawn) throws Exception {
        plugin.getConfig().set("straw-beds.enabled", true);
        plugin.getConfig().set("straw-beds.max-beds", 1);
        plugin.getConfig().set("straw-beds.usage-mode", joint ? "joint" : "separate");
        plugin.getConfig().set("straw-beds.joint-use-limit", respawnUses);
        plugin.getConfig().set("straw-beds.sleep-use-limit", -1);
        plugin.getConfig().set("straw-beds.respawn-use-limit", respawnUses);
        plugin.getConfig().set("straw-beds.bed-cooldown", 33);
        plugin.getConfig().set("teleport-provider", "vanilla");
        plugin.getConfig().set("respawn-menu-open-delay-ticks", 0L);
        plugin.getConfig().set("respawn-menu-timeout-seconds", 10L);
        plugin.getConfig().set("spawn-on-sky", true);
        plugin.getPlayerBedStore().applyStrawBedMode(plugin.getConfig());
        plugin.getStrawBeds().reloadCleanup();
        strawMenuMat = RegistrationQuotaProbe.placeBed(world, x, Material.STRAW_BED);
        world.getBlockAt(x - 1, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(x, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(x + 1, 99, 0).setType(Material.STONE, false);
        world.addPluginChunkTicket(x >> 4, 0, probe);
        world.addPluginChunkTicket(x >> 4, -1, probe);
        strawDestination = new Location(world, x + 1.5, 100, 0.5);
        strawJava = new TestPlayer(false);
        strawBedrock = new TestPlayer(true);
        strawRetry = new TestPlayer(false);
        strawMenuActors.put(strawJava.player, "earlier Java menu at x=" + x);
        strawMenuActors.put(strawBedrock.player, "earlier Bedrock menu at x=" + x);
        strawMenuActors.put(strawRetry.player, "earlier retry menu at x=" + x);
        for (TestPlayer client : List.of(strawJava, strawBedrock, strawRetry)) {
            client.location = strawDestination.clone();
            me.happy.rustbeds.utils.PlayerUtils.registerRespawnPoint(client.player, strawMenuMat,
                    BedData.RespawnPointType.STRAW_BED);
            if (client == strawJava) {
                strawMenuId = BedsUtils.getRespawnPointUuid(strawMenuMat);
                require(strawMenuId != null, "registered a native Straw Bed for the menus");
                plugin.getConfig().set("exclusive-bed", false);
            }
            if (respawn) {
                client.respawn(true);
            } else if (client != strawRetry) {
                RespawnMenuHandler.openCommandMenu(client.player);
            }
        }
    }

    private List<String> strawViewerLore() {
        return strawJava.view.getTopInventory().getItem(0).getItemMeta().lore().stream()
                .map(PlainTextComponentSerializer.plainText()::serialize).toList();
    }

    private void prepareUnloadedStraw() throws Exception {
        openStrawMenus(2, false, 904, false);
        for (var viewer : List.of(strawJava, strawBedrock)) {
            menus.onQuit(new PlayerQuitEvent(viewer.player, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        }
        int chunk = strawMenuMat.getX() >> 4;
        world.removePluginChunkTicket(chunk, 0, probe);
        world.removePluginChunkTicket(chunk, -1, probe);
        world.unloadChunkRequest(chunk, 0);
    }

    private void startUnloadedStrawRespawn() {
        require(!world.isChunkLoaded(strawMenuMat.getX() >> 4, 0), "Straw Bed unloaded before the death menu");
        strawRetry.location = defaultSpawn.clone();
        strawRetry.respawn(false);
    }

    private void selectUnloadedStraw() {
        var mat = strawRetry.view.getTopInventory().getItem(0);
        require(mat.getType() == Material.STRAW_BED
                        && "AVAILABLE".equals(mat.getItemMeta().getPersistentDataContainer()
                                .get(PluginKeys.menuStatus(), PersistentDataType.STRING))
                        && mat.getItemMeta().getLore().stream()
                        .anyMatch(line -> line.contains("Respawn uses: 2")),
                "death menu verified the Straw Bed balance before selection");
        click(strawRetry.view, 0);
    }

    private void verifyUnloadedStrawRespawn() throws Exception {
        require(strawRetry.location.getBlockX() == strawDestination.getBlockX() && !strawRetry.hasPendingSpawn()
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1,
                "expected one successful Straw Bed arrival at " + strawDestination + ", got " + strawRetry.location
                        + ", pending=" + strawRetry.hasPendingSpawn() + ", uses="
                        + plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn());
        probe.getLogger().info("UNLOADED_STRAW_RESPAWN_PROBE_PASSED");
    }

    private void openSharedDisplayDetails() throws Exception {
        var list = (SimpleForm) forms.currentForm(strawBedrock.id);
        forms.respond(strawBedrock.id, list, Integer.toString(strawButton(list, "Respawn point details")));
    }

    private void spendSharedDisplayUse() throws Exception {
        strawDisplaySnapshot = (SimpleForm) forms.currentForm(strawBedrock.id);
        require(strawViewerLore().contains("Respawn uses: 1")
                        && strawDisplaySnapshot.content().contains("Respawn uses: 1"),
                "Java and Bedrock initially showed the shared Straw Bed's last respawn use");
        var store = plugin.getPlayerBedStore();
        var point = store.readOwnedPoint(strawRetry.id, strawMenuId);
        var use = plugin.getStrawBeds().reserveRespawn(strawRetry.player, point, strawMenuId);
        require(use != null, "another owner reserved the displayed use");
        plugin.getStrawBeds().completeRespawn(use);
        require(store.readStrawBedUses(strawMenuId).respawn() == 0
                        && store.readOwnedPoint(strawRetry.id, strawMenuId).getBedCooldown() > System.currentTimeMillis()
                        && store.readOwnedPoint(strawJava.id, strawMenuId).getBedCooldown() == 0,
                "successful settlement exposed the current balance and only the actor's cooldown");
    }

    private void verifySharedDisplayRefresh() throws Exception {
        require(strawViewerLore().contains("Respawn uses: 0"),
                "the existing refresh made the all-Straw Java list current after another owner's use");
        require(forms.currentForm(strawBedrock.id) == strawDisplaySnapshot
                        && strawDisplaySnapshot.content().contains("Respawn uses: 1"),
                "the open Bedrock details kept the original snapshot");
        forms.respond(strawBedrock.id, strawDisplaySnapshot, "");
    }

    private void selectSharedDisplayRow() throws Exception {
        var list = (SimpleForm) forms.currentForm(strawBedrock.id);
        forms.respond(strawBedrock.id, list, Integer.toString(strawButton(list, "Straw Bed")));
    }

    private void openSharedDisplayPreview() throws Exception {
        var actions = (SimpleForm) forms.currentForm(strawBedrock.id);
        forms.respond(strawBedrock.id, actions, Integer.toString(strawButton(actions, "Straw Bed")));
    }

    private void unloadSharedDisplayMat() {
        var actions = (SimpleForm) forms.currentForm(strawBedrock.id);
        require(actions != null && actions != strawDisplaySnapshot
                        && actions.content().contains("Respawn uses: 0"),
                "selecting the row opened a Bedrock preview with the current balance");
        int chunkX = strawMenuMat.getX() >> 4;
        world.removePluginChunkTicket(chunkX, 0, probe);
        world.removePluginChunkTicket(chunkX, -1, probe);
        world.unloadChunkRequest(chunkX, 0);
    }

    private void verifyColdStrawDisplay() {
        require(!world.isChunkLoaded(strawMenuMat.getX() >> 4, 0)
                        && strawViewerLore().stream().noneMatch(line -> line.startsWith("Respawn uses:")),
                "the next Java refresh omitted an old balance while the Straw Bed chunk was unloaded");
        for (var viewer : List.of(strawJava, strawBedrock)) {
            menus.onQuit(new PlayerQuitEvent(viewer.player, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        }
    }

    private void selectStrawRespawnMenus(int respawnUses) throws Exception {
        ItemStack item = strawJava.view.getTopInventory().getItem(0);
        require(item != null && item.getType() == Material.STRAW_BED
                        && item.getItemMeta().lore().stream().map(PlainTextComponentSerializer.plainText()::serialize)
                        .anyMatch(line -> line.contains("Sleep uses: Unlimited")),
                "Java displays a Straw Bed choice and its remaining-use details");
        SimpleForm form = (SimpleForm) forms.currentForm(strawBedrock.id);
        int button = -1;
        for (int i = 0; i < form.buttons().size(); i++) {
            if (form.buttons().get(i).text().contains("Straw Bed")) {
                button = i;
                break;
            }
        }
        require(button >= 0 && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == respawnUses,
                "Bedrock displays a Straw Bed choice and rendering spends nothing");
        click(strawJava.view, 0);
        forms.respond(strawBedrock.id, form, Integer.toString(button));
    }

    private void verifyStrawArrivalsAndRetry() throws Exception {
        require(strawJava.location.equals(strawDestination) && strawBedrock.location.equals(strawDestination)
                        && !strawJava.hasPendingSpawn() && !strawBedrock.hasPendingSpawn(),
                "Java and Bedrock choices reached the safe Straw Bed destination");
        require(plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1
                        && plugin.getPlayerBedStore().readOwnedPoint(strawJava.id, strawMenuId).getBedCooldown()
                        > System.currentTimeMillis() + 29000,
                "two confirmed arrivals spend two uses and start the separately configured cooldown");
        strawJava.respawn(false);
    }

    private void failStrawRespawn() throws Exception {
        require(strawJava.location.equals(defaultSpawn) && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1,
                "the Straw Bed cooldown sends the player to fallback without using the mat");
        strawRetry.failNextTeleport = true;
        click(strawRetry.view, 0);
    }

    private void verifyStrawFallbackAndRetry() throws Exception {
        require(strawRetry.location.equals(defaultSpawn)
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1
                        && plugin.getPlayerBedStore().readOwnedPoint(strawRetry.id, strawMenuId).getBedCooldown() == 0L,
                "a failed Straw Bed teleport falls back with its use and cooldown intact");
        strawRetry.respawn(true);
    }

    private void openStaleStrawChoices() {
        staleStrawJava = new TestPlayer(false);
        staleStrawBedrock = new TestPlayer(true);
        for (TestPlayer client : List.of(staleStrawJava, staleStrawBedrock)) {
            client.location = strawDestination.clone();
            me.happy.rustbeds.utils.PlayerUtils.registerRespawnPoint(client.player, strawMenuMat,
                    BedData.RespawnPointType.STRAW_BED);
            client.respawn(true);
        }
    }

    private void chooseLastStrawUse() {
        click(strawRetry.view, 0);
    }

    private void verifyLastSeparateRespawn() throws Exception {
        require(strawRetry.location.equals(strawDestination) && !strawRetry.hasPendingSpawn()
                        && strawMenuMat.getType() == Material.STRAW_BED
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 0,
                "the last Separate respawn arrived safely and preserved the mat with unlimited sleep");
        require(staleStrawJava.view.getTopInventory().getItem(0).getType() == Material.STRAW_BED,
                "Java still shows the pre-exhaustion choice");
        var form = (SimpleForm) forms.currentForm(staleStrawBedrock.id);
        click(staleStrawJava.view, 0);
        forms.respond(staleStrawBedrock.id, form, Integer.toString(strawButton(form, "Straw Bed")));
    }

    private void verifyStaleStrawChoicesAndStartTimeout() throws Exception {
        var store = plugin.getPlayerBedStore();
        require(!strawDestination.equals(staleStrawJava.location) && !strawDestination.equals(staleStrawBedrock.location)
                        && store.readOwnedPoint(staleStrawJava.id, strawMenuId).getBedCooldown() == 0
                        && store.readOwnedPoint(staleStrawBedrock.id, strawMenuId).getBedCooldown() == 0,
                "stale Java and Bedrock choices were refused without starting cooldown");
        Block otherBed = RegistrationQuotaProbe.placeBed(world, 752);
        world.getBlockAt(753, 99, 0).setType(Material.STONE, false);
        staleStrawJava.location = new Location(world, 753.5, 100, 0.5);
        me.happy.rustbeds.utils.PlayerUtils.registerRespawnPoint(staleStrawJava.player, otherBed,
                BedData.RespawnPointType.BED);
        require(store.setPrimaryPoint(staleStrawJava.id, strawMenuId), "saved the exhausted mat as the primary fixture");
        plugin.getConfig().set("respawn-menu-timeout-seconds", 1L);
        staleStrawJava.respawn(true);
    }

    private void verifyStrawPrimaryTimeout() throws Exception {
        var store = plugin.getPlayerBedStore();
        require(defaultSpawn.equals(staleStrawJava.location) && !staleStrawJava.hasPendingSpawn()
                        && strawMenuId.equals(store.readPrimaryPointId(staleStrawJava.id))
                        && store.readStrawBedUses(strawMenuId).respawn() == 0,
                "timeout rejected the exhausted saved primary and fell back with its registration intact");
    }

    private void openJointBedrockDetails() throws Exception {
        var item = strawRetry.view.getTopInventory().getItem(0);
        var lore = item.getItemMeta().lore().stream().map(PlainTextComponentSerializer.plainText()::serialize).toList();
        require(lore.stream().anyMatch(line -> line.equals("Shared uses: 1"))
                        && lore.stream().noneMatch(line -> line.contains("Sleep uses:") || line.contains("Respawn uses:")),
                "Java shows a single Joint balance");
        var form = (SimpleForm) forms.currentForm(strawBedrock.id);
        forms.respond(strawBedrock.id, form, Integer.toString(strawButton(form, "Respawn point details")));
    }

    private void chooseLastJointUse() {
        var details = (SimpleForm) forms.currentForm(strawBedrock.id);
        require(details != null && details.content().contains("Shared uses: 1") && !details.content().contains("Sleep uses:")
                        && !details.content().contains("Respawn uses:"),
                "Bedrock's read-only details show the same single Joint balance");
        click(strawRetry.view, 0);
    }

    private static int strawButton(SimpleForm form, String label) {
        for (int index = 0; index < form.buttons().size(); index++) {
            if (ChatColor.stripColor(form.buttons().get(index).text()).contains(label)) {
                return index;
            }
        }
        throw new AssertionError("Missing Bedrock choice " + label);
    }

    private void verifyLastStrawUse() throws Exception {
        require(strawRetry.location.equals(strawDestination) && !strawRetry.hasPendingSpawn(),
                "the final Joint respawn arrived at " + strawDestination + " (actual " + strawRetry.location + ")");
        require(strawMenuMat.getType().isAir() && strawMenuMat.getRelative(BlockFace.WEST).getType().isAir()
                        && plugin.getPlayerBedStore().readOwnedPoint(strawJava.id, strawMenuId) == null,
                "the final Joint arrival removed both halves and ownership");
    }

    private void verifyUnlimitedStrawArrivals() throws Exception {
        require(strawJava.location.equals(strawDestination) && strawBedrock.location.equals(strawDestination)
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == -1,
                "two confirmed respawns leave the unlimited Straw Bed intact");
        strawJava.respawn(false);
    }

    private void verifyUnlimitedStrawCooldown() throws Exception {
        require(strawJava.location.equals(defaultSpawn) && strawMenuMat.getType() == Material.STRAW_BED
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == -1,
                "unlimited wear still respects cooldown and fallback");
        strawRetry.quit();
        world.removePluginChunkTicket(760 >> 4, 0, probe);
        world.removePluginChunkTicket(760 >> 4, -1, probe);
    }

    private void openStrawContention(String name, String mode, int uses, int x) throws Exception {
        var cleanupFailure = cleanUpStrawContention(null);
        if (cleanupFailure != null) {
            throw new AssertionError("Could not close the previous Straw Bed contention case", cleanupFailure);
        }
        var config = plugin.getConfig();
        config.set("straw-beds.usage-mode", mode);
        config.set("straw-beds.joint-use-limit", uses);
        config.set("straw-beds.sleep-use-limit", uses);
        config.set("straw-beds.respawn-use-limit", uses);
        config.set("teleport-provider", "multiverse");
        config.set("command-on-spawn", "");
        plugin.getPlayerBedStore().applyStrawBedMode(config);
        plugin.getStrawBeds().reloadCleanup();
        world.addPluginChunkTicket(x >> 4, 0, probe);
        world.addPluginChunkTicket((x - 1) >> 4, 0, probe);
        world.addPluginChunkTicket(x >> 4, -1, probe);
        world.getBlockAt(x - 1, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(x, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(x + 1, 99, 0).setType(Material.STONE, false);
        strawMenuMat = RegistrationQuotaProbe.placeBed(world, x, Material.STRAW_BED);
        strawSleeper = new InventoryDragChecks.PaperMenu(world);
        strawJava = new TestPlayer(false);
        strawDestination = new Location(world, x + 1.5, 100, 0.5);
        strawJava.location = strawDestination.clone();
        PlayerUtils.registerRespawnPoint(strawSleeper.player, strawMenuMat, BedData.RespawnPointType.STRAW_BED);
        PlayerUtils.registerRespawnPoint(strawJava.player, strawMenuMat, BedData.RespawnPointType.STRAW_BED);
        strawMenuId = BedsUtils.getRespawnPointUuid(strawMenuMat);
        require(strawMenuId != null
                        && plugin.getPlayerBedStore().readOwnedPoint(strawSleeper.player.getUniqueId(), strawMenuId) != null
                        && plugin.getPlayerBedStore().readOwnedPoint(strawJava.id, strawMenuId) != null,
                "both owners registered the same physical Straw Bed");
        strawContention = new StrawContention(name, strawJava);
        strawContention.restoreTransport = TeleportCompletionChecks.controlMultiverse(
                strawContention::intercept, failure -> strawCallbackFailure.compareAndSet(null, failure));
        strawJava.respawn(true);
    }

    private void selectDuringSleep(Location expected) throws Exception {
        setStrawNight();
        StrawBedChecks.sleep(strawSleeper.player, strawMenuMat);
        selectStrawMove(expected);
    }

    private void selectStrawMove(Location expected) {
        strawContention.expect(expected);
        click(strawJava.view, 0);
    }

    private void injectUnexpectedStrawMove() {
        if (Boolean.getBoolean("rustbeds.probe.unexpected-straw-move")) {
            expectPendingStrawMove(defaultSpawn);
            var actor = strawContention.owner.player;
            Bukkit.getScheduler().runTask(probe,
                    () -> PaperLib.teleportAsync(actor, defaultSpawn.clone().add(2, 0, 0)));
        }
    }

    private void completeSleepBeforeArrival() throws Exception {
        require(strawContention.isPending() && strawJava.hasPendingSpawn(),
                "the controlled move is pending at completed wake");
        completeStrawSleep();
    }

    private void completeStrawSleep() throws Exception {
        StrawBedChecks.tickSleeper(strawSleeper.player, 100);
        world.setTime(0);
        strawSleeper.player.wakeup(false);
        require(!strawSleeper.player.isSleeping(), "the rested Straw Bed owner woke at morning");
    }

    private void verifySleepFirst() {
        expectPendingStrawMove(defaultSpawn);
        finishStrawMove(true);
        require(defaultSpawn.equals(strawJava.location) && !strawJava.hasPendingSpawn()
                        && strawMenuMat.getType().isAir() && strawMenuMat.getRelative(BlockFace.WEST).getType().isAir(),
                "a sleep admitted first gets the last Joint use and the other owner reaches fallback");
    }

    private void selectForContestedRespawn() {
        selectStrawMove(strawDestination);
    }

    private void verifyJointRespawnHasPriority() throws Exception {
        expectPendingStrawMove();
        setStrawNight();
        require(!StrawBedChecks.trySleep(strawSleeper.player, strawMenuMat),
                "a respawn admitted first holds the final Joint use");
        changeStrawModeThroughReload(true);
    }

    private void verifyLateStrawArrival() throws Exception {
        expectPendingStrawMove();
        require(strawJava.messages.stream().anyMatch(message -> message.contains("teleport is still pending")),
                "the provider sent only a nonterminal no-response notification");
        setStrawNight();
        require(!StrawBedChecks.trySleep(strawSleeper.player, strawMenuMat),
                "the last Joint use is still held after the no-response notification");
        finishAndVerifyWear();
        changeStrawModeThroughReload(false);
    }

    private void changeStrawModeThroughReload(boolean blocked) throws Exception {
        var file = plugin.getDataPath().resolve("config.yml");
        byte[] previous = Files.readAllBytes(file);
        var candidate = new YamlConfiguration();
        candidate.loadFromString(plugin.getConfig().saveToString());
        candidate.set("straw-beds.usage-mode", "separate");
        try {
            candidate.save(file.toFile());
            try {
                plugin.reloadPluginSettings();
                require(!blocked && plugin.getConfig().getString("straw-beds.usage-mode").equals("separate"),
                        "mode reload can activate after reservations finish");
            } catch (IOException exception) {
                require(blocked && exception.getMessage().contains("active Straw Bed sleeps and respawns")
                                && plugin.getConfig().getString("straw-beds.usage-mode").equals("joint")
                                && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1,
                        "mode reload reports the pending move and retains the live Joint budget");
            }
        } finally {
            Files.write(file, previous);
        }
    }

    private void failContestedRespawn() {
        expectPendingStrawMove();
        finishStrawMove(false);
        strawContention.expect(defaultSpawn);
    }

    private void verifyCancelledAndEarlySleep() throws Exception {
        expectPendingStrawMove(defaultSpawn);
        require(strawCooldown(strawJava.id) == 0
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).sleep() == 1,
                "terminal failure released the use and left cooldown untouched while fallback is pending");
        setStrawNight();
        Listener veto = new Listener() {
            @EventHandler(priority = EventPriority.HIGHEST)
            public void cancelEntry(PlayerBedEnterEvent event) {
                if (event.getPlayer() == strawSleeper.player) {
                    event.setCancelled(true);
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(veto, probe);
        try {
            require(!StrawBedChecks.trySleep(strawSleeper.player, strawMenuMat), "another plugin cancelled bed entry");
        } finally {
            HandlerList.unregisterAll(veto);
        }
        StrawBedChecks.sleep(strawSleeper.player, strawMenuMat);
        strawSleeper.player.wakeup(false);
        finishStrawMove(true);
    }

    private void finishSleepAfterEarlyWake() throws Exception {
        require(defaultSpawn.equals(strawJava.location) && !strawJava.hasPendingSpawn()
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).sleep() == 1,
                "cancelled entry and early wake preserved the last Joint use");
        setStrawNight();
        StrawBedChecks.sleep(strawSleeper.player, strawMenuMat);
        Player sleeper = strawSleeper.player;
        Listener quitOnWake = new Listener() {
            @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
            public void quitDuringWake(PlayerBedLeaveEvent event) {
                if (event.getPlayer() == sleeper) {
                    new PlayerQuitEvent(sleeper, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED).callEvent();
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(quitOnWake, probe);
        try {
            completeStrawSleep();
        } finally {
            HandlerList.unregisterAll(quitOnWake);
        }
        strawSleeper.disconnect();
        strawSleeper.close();
        require(!sleeper.isConnected(), "the completed sleeper disconnected before deferred wear");
        strawSleeper = null;
    }

    private void verifyRetriedSleep() {
        require(strawMenuMat.getType().isAir() && strawMenuMat.getRelative(BlockFace.WEST).getType().isAir(),
                "the completed wake spends the last use exactly once");
    }

    private void verifyDisconnectedSleep() throws Exception {
        require(strawMenuMat.getType() == Material.STRAW_BED
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).exhausted(),
                "completed wake spends the last use and leaves wear pending for the disconnected owner");
    }

    private void verifySeparateSleepBeforeArrival() throws Exception {
        expectPendingStrawMove();
        var uses = plugin.getPlayerBedStore().readStrawBedUses(strawMenuId);
        require(strawMenuMat.getType() == Material.STRAW_BED && uses.sleep() == 0 && uses.respawn() == 1,
                "Separate sleep spent only its own last use and preserved the mat for the pending move");
        finishAndVerifyWear();
    }

    private void selectUnlimitedBypass() throws Exception {
        strawJava.skipCooldown = true;
        selectDuringSleep(strawDestination);
    }

    private void verifyUnlimitedContention() throws Exception {
        expectPendingStrawMove();
        finishStrawMove(true);
        var uses = plugin.getPlayerBedStore().readStrawBedUses(strawMenuId);
        require(strawDestination.equals(strawJava.location) && !strawJava.hasPendingSpawn()
                        && strawMenuMat.getType() == Material.STRAW_BED && uses.sleep() == -1 && uses.respawn() == -1
                        && strawCooldown(strawJava.id) == 0,
                "unlimited Joint admitted both actions and honored the respawning owner's cooldown bypass");
    }

    private void verifyLateStrawResultAfterQuit() throws Exception {
        expectPendingStrawMove();
        strawJava.quit();
        setStrawNight();
        StrawBedChecks.sleep(strawSleeper.player, strawMenuMat);
        finishStrawMove(true);
        require(strawJava.hasPendingSpawn() && strawCooldown(strawJava.id) == 0
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1,
                "a late result after quit cannot debit the mat or clear recovery");
        completeStrawSleep();
    }

    private void verifyStaleStrawSession() throws Exception {
        expectPendingStrawMove();
        String updatedSpawn = PendingSpawn.fromLocation(defaultSpawn.clone().add(1, 0, 0)).encode();
        strawJava.data.set(PluginKeys.spawnLoc(), PersistentDataType.STRING, updatedSpawn);
        finishStrawMove(true);
        require(updatedSpawn.equals(strawJava.data.get(PluginKeys.spawnLoc(), PersistentDataType.STRING))
                        && strawCooldown(strawJava.id) == 0,
                "a stale result preserves the newer recovery and releases its use without cooldown");
        setStrawNight();
        StrawBedChecks.sleep(strawSleeper.player, strawMenuMat);
        completeStrawSleep();
    }

    private void replaceMatDuringMove() throws Exception {
        expectPendingStrawMove();
        String old = strawMenuId;
        Block foot = strawMenuMat.getRelative(BlockFace.WEST);
        var replaced = List.of(foot.getState(), strawMenuMat.getState());
        RegistrationQuotaProbe.placeBed(world, strawMenuMat.getX(), Material.STRAW_BED);
        new BlockMultiPlaceEvent(replaced, foot.getRelative(BlockFace.DOWN), ItemStack.of(Material.STRAW_BED),
                strawSleeper.player, true, EquipmentSlot.HAND).callEvent();
        PlayerUtils.registerRespawnPoint(strawJava.player, strawMenuMat, BedData.RespawnPointType.STRAW_BED);
        strawMenuId = BedsUtils.getRespawnPointUuid(strawMenuMat);
        require(strawMenuId != null && !old.equals(strawMenuId), "replacement received a distinct binding");
        finishStrawMove(true);
        require(strawMenuMat.getType() == Material.STRAW_BED && strawCooldown(strawJava.id) == 0
                        && plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).respawn() == 1,
                "arrival for the old binding cannot spend, cool down, or break the replacement");
    }

    private void expectPendingStrawMove() {
        expectPendingStrawMove(strawDestination);
    }

    private void expectPendingStrawMove(Location expected) {
        require(strawContention.isPending() && strawJava.hasPendingSpawn()
                        && expected.equals(strawContention.actualDestination),
                "expected a pending move to " + expected + "; " + strawContention.attemptState());
    }

    private long strawCooldown(UUID owner) throws Exception {
        return plugin.getPlayerBedStore().readOwnedPoint(owner, strawMenuId).getBedCooldown();
    }

    private void finishAndVerifyWear() {
        long started = System.currentTimeMillis();
        boolean[] committed = {false};
        Listener wear = new Listener() {
            @EventHandler
            public void observeWear(BlockBreakEvent event) throws Exception {
                if (event.getBlock().equals(strawMenuMat) && event.getPlayer() == strawJava.player) {
                    try {
                        long cooldown = strawCooldown(strawJava.id);
                        committed[0] = plugin.getPlayerBedStore().readStrawBedUses(strawMenuId).exhausted()
                                && cooldown >= started + 33_000L && cooldown <= System.currentTimeMillis() + 33_000L
                                && strawCooldown(strawSleeper.player.getUniqueId()) == 0;
                    } catch (Exception | AssertionError | LinkageError failure) {
                        strawCallbackFailure.compareAndSet(null, failure);
                    }
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(wear, probe);
        try {
            finishStrawMove(true);
            require(committed[0] && strawDestination.equals(strawJava.location) && !strawJava.hasPendingSpawn()
                            && strawMenuMat.getType().isAir() && strawMenuMat.getRelative(BlockFace.WEST).getType().isAir(),
                    "successful arrival committed the final use and only its owner's cooldown before removing both halves");
        } finally {
            HandlerList.unregisterAll(wear);
        }
    }

    private void finishStrawMove(boolean arrive) {
        require(strawContention.isPending(), "the controlled Straw Bed move is pending; "
                + strawContention.attemptState());
        if (arrive) {
            strawContention.owner.location = strawContention.actualDestination.clone();
        }
        strawContention.move.complete(arrive);
    }

    private Throwable cleanUpStrawContention(Throwable failure) {
        try {
            if (strawContention != null) {
                var current = strawContention;
                strawContention = null;
                try {
                    if (failure == null) {
                        require(!current.isPending() && current.expectedDestination == null,
                                "unfinished Straw Bed move; " + current.attemptState());
                    }
                } finally {
                    current.close();
                }
            }
        } catch (RuntimeException | AssertionError | LinkageError cleanupFailure) {
            failure = recordCleanupFailure(failure, cleanupFailure);
        }
        try {
            closeStrawSleeper();
        } catch (Exception | AssertionError | LinkageError cleanupFailure) {
            failure = recordCleanupFailure(failure, cleanupFailure);
        }
        return failure;
    }

    private static Throwable recordCleanupFailure(Throwable failure, Throwable cleanupFailure) {
        if (failure == null) {
            return cleanupFailure;
        }
        failure.addSuppressed(cleanupFailure);
        return failure;
    }

    private final class StrawContention {
        private final String name;
        private final TestPlayer owner;
        private Location expectedDestination;
        private Location actualDestination;
        private CompletableFuture<Boolean> move;
        private int attempts;
        private Runnable restoreTransport = () -> {};

        private StrawContention(String name, TestPlayer owner) {
            this.name = name;
            this.owner = owner;
            strawMenuActors.put(owner.player, "contention case " + name);
        }

        private void expect(Location destination) {
            require(!isPending() && expectedDestination == null, "cannot arm another move; " + attemptState());
            expectedDestination = destination.clone();
        }

        private CompletableFuture<Boolean> intercept(Player actor, Location destination) {
            String actual = " actualActor=" + actor.getName() + "/" + actor.getUniqueId()
                    + " (" + strawMenuActors.getOrDefault(actor, "unrelated player") + ")"
                    + " actualDestination=" + destination;
            if (actor != owner.player || strawContention != this) {
                probe.getLogger().info("Delegated Straw Bed transport call " + attemptState() + actual);
                return null;
            }
            require(!isPending(), "Overlapping Straw Bed transport call " + attemptState() + actual);
            require(destination.equals(expectedDestination),
                    "Unexpected Straw Bed transport call " + attemptState() + actual);
            probe.getLogger().info("Accepted Straw Bed transport call " + attemptState() + actual);
            attempts++;
            expectedDestination = null;
            actualDestination = destination.clone();
            move = new CompletableFuture<>();
            return move;
        }

        private boolean isPending() {
            return move != null && !move.isDone();
        }

        private String attemptState() {
            String state = move == null ? "idle" : isPending() ? "pending" : "completed";
            return "case=" + name + " attempts=" + attempts + " state=" + state
                    + " expectedActor=" + owner.player.getName() + "/" + owner.id
                    + " expectedDestination=" + (isPending() ? actualDestination : expectedDestination);
        }

        private void close() {
            try {
                restoreTransport.run();
            } finally {
                try {
                    owner.online = false;
                    menus.onQuit(new PlayerQuitEvent(owner.player, (Component) null,
                            PlayerQuitEvent.QuitReason.DISCONNECTED));
                } finally {
                    if (isPending()) {
                        move.complete(false);
                    }
                }
            }
        }
    }

    private void setStrawNight() throws ReflectiveOperationException {
        world.setTime(15_000L);
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        level.getClass().getMethod("updateSkyBrightness").invoke(level);
    }

    private void closeStrawSleeper() throws Exception {
        if (strawSleeper != null) {
            var sleeper = strawSleeper;
            strawSleeper = null;
            try {
                if (sleeper.player.isSleeping()) {
                    sleeper.player.wakeup(false);
                }
            } finally {
                sleeper.close();
            }
        }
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

    private void startColdRespawn() {
        require(!world.isChunkLoaded(coldSpawn.getBlockX() >> 4, coldSpawn.getBlockZ() >> 4),
                "the Paper destination starts in an unloaded chunk");
        stalledRespawn = new TestPlayer(false);
        stalledRespawn.savePoint(0L);
        stalledRespawn.delayAsyncTeleport = true;
        stalledRespawn.respawn(true, coldSpawn);
    }

    private void closeForColdTeleport() {
        require(stalledRespawn.hasMenu(), "the cold recovery test opened a death menu");
        stalledRespawn.close(InventoryCloseEvent.Reason.PLAYER);
    }

    private void reconcileLatePaperArrival() {
        stalledRespawn.assertHeld();
        require(!stalledRespawn.hasMenu() && stalledRespawn.hasPendingSpawn() && stalledRespawn.asyncTeleports == 1
                        && stalledRespawn.teleports == 0 && stalledRespawn.messages.stream().anyMatch(
                                message -> message.contains("still pending")),
                "unanswered Paper teleport left the closed sky menu in visible recovery");
        RespawnMenuHandler.openCommandMenu(stalledRespawn.player);
        require(!TeleportUtils.teleport(stalledRespawn.player, () -> defaultSpawn,
                        outcome -> { throw new AssertionError("unexpected competing move"); }),
                "other RustBeds teleports share the unanswered move reservation");
        require(stalledRespawn.asyncTeleports == 1 && TeleportUtils.isInFlight(stalledRespawn.player),
                "recovery retained the original cold move");
        stalledRespawn.completeAsyncTeleport();
        require(coldSpawn.equals(stalledRespawn.location) && !stalledRespawn.hasPendingSpawn(),
                "late Paper success cleared only its pending spawn");
        stalledRespawn.assertRestored();
    }

    private void startExceptionalPaperRecovery() {
        PlayerUtils.writePendingSpawn(stalledRespawn.player, PendingSpawn.fromLocation(coldSpawn));
        RespawnMenuHandler.openCommandMenu(stalledRespawn.player);
    }

    private void failPaperRecovery() {
        require(stalledRespawn.asyncTeleports == 2, "second cold Paper move reached the async entry point");
        stalledRespawn.asyncTeleport.completeExceptionally(new IllegalStateException("Injected Paper transport failure"));
    }

    private void retryPaperRecovery() {
        require(stalledRespawn.hasPendingSpawn() && !TeleportUtils.isInFlight(stalledRespawn.player)
                        && stalledRespawn.messages.stream().anyMatch(message -> message.contains("Could not reach")),
                "terminal Paper exception released the move and kept the original pending spawn");
        RespawnMenuHandler.openCommandMenu(stalledRespawn.player);
    }

    private void startPaperRecoveryToReplace() {
        require(stalledRespawn.asyncTeleports == 3, "/beds dispatched a retry after the terminal exception");
        stalledRespawn.completeAsyncTeleport();
        require(!stalledRespawn.hasPendingSpawn(), "the Paper retry recovered the pending spawn");
        startExceptionalPaperRecovery();
    }

    private void replacePendingDuringPaperMove() {
        String replacement = PlayerUtils.writePendingSpawn(stalledRespawn.player, PendingSpawn.fromLocation(defaultSpawn));
        stalledRespawn.completeAsyncTeleport();
        require(replacement.equals(PlayerUtils.readPendingSpawn(stalledRespawn.player)),
                "old Paper success preserved a newer pending destination");
        RespawnMenuHandler.openCommandMenu(stalledRespawn.player);
    }

    private void startCurrentStaffTeleport() throws Exception {
        require(defaultSpawn.equals(stalledRespawn.location) && !stalledRespawn.hasPendingSpawn(),
                "the newer pending spawn remained recoverable");
        adminTarget = new TestPlayer(false);
        adminTarget.delayAsyncTeleport = true;
        adminColdPointId = UUID.randomUUID().toString();
        var points = new PlayerBedsData();
        Block bed = RegistrationQuotaProbe.placeBed(world, 120);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), adminColdPointId);
        points.getPlayerBedData().put(adminColdPointId, new BedData(BedData.RespawnPointType.BED, "Cold staff target",
                Material.RED_BED, "120:100:0", "51200.5:101:8.5", world.getName(), 0L, false));
        require(plugin.getPlayerBedStore().savePlayerBeds(adminTarget.id, points), "saved staff teleport fixture");
        selectColdStaffTarget(bedrock);
    }

    private void verifyCurrentStaffTeleport() throws Exception {
        require(adminTarget.asyncTeleports == 1 && forms.currentForm(bedrock.id) == null,
                "accepted Bedrock response started exactly one cold staff move");
        adminTarget.completeAsyncTeleport();
        require(adminReturnCount == 1 && forms.currentForm(bedrock.id) instanceof SimpleForm,
                "current Bedrock response returned to the action menu");
        bedrock.messages.clear();
        selectColdStaffTarget(bedrock);
    }

    private void replaceStaffForm() {
        require(adminTarget.asyncTeleports == 2, "second Bedrock response started its own move");
        require(bedrock.messages.stream().anyMatch(message -> message.contains("still pending"))
                        && TeleportUtils.isInFlight(adminTarget.player) && forms.currentForm(bedrock.id) == null,
                "staff timeout reported a pending move without treating it as failure or returning to the action menu");
        AdminBedsMenuHandler.openOwnerMenu(bedrock.player, 0);
        newerAdminForm = forms.currentForm(bedrock.id);
        require(newerAdminForm instanceof SimpleForm, "replacement staff form opened before the result");
    }

    private void verifyReplacedStaffForm() throws Exception {
        adminTarget.completeAsyncTeleport();
        require(adminReturnCount == 1 && forms.currentForm(bedrock.id) == newerAdminForm,
                "late result could not replace a newer Bedrock form");
        selectColdStaffTarget(java);
    }

    private void replaceJavaStaffInventory() {
        require(adminTarget.asyncTeleports == 3, "Java selection started another staff move");
        previousView = java.open(Bukkit.createInventory(null, 9));
    }

    private void verifyReplacedJavaStaffInventory() throws Exception {
        adminTarget.completeAsyncTeleport();
        require(adminReturnCount == 1 && java.view == previousView, "staff result did not reopen stale Java inventory");
        AuditLogChecks.awaitWrites();
        var log = plugin.getDataFolder().toPath().resolve("Logs/admin-audit-" + LocalDate.now() + ".log");
        var entries = Files.readString(log).split("--------------------------------------------------------------------------------");
        var moves = Arrays.stream(entries).filter(entry -> entry.contains(adminColdPointId)).toList();
        require(moves.size() == 3 && moves.stream().allMatch(entry -> entry.contains("TELEPORT POINT")
                        && entry.contains(adminTarget.id.toString()))
                        && moves.get(0).contains(bedrock.id.toString()) && moves.get(1).contains(bedrock.id.toString())
                        && moves.get(2).contains(java.id.toString()),
                "all confirmed staff moves retained their audit attribution");
        forms.respond(bedrock.id, newerAdminForm, "");
        java.close(InventoryCloseEvent.Reason.PLUGIN);
    }

    private void selectColdStaffTarget(TestPlayer admin) throws Exception {
        var holder = new AdminBedsMenuHolder(admin.id, AdminBedsMenuHolder.ViewType.TELEPORT_TARGET_LIST, 0, 0,
                adminTarget.id, adminColdPointId);
        Inventory inventory = Bukkit.createInventory(holder, 54);
        holder.setInventory(inventory);
        var teleport = AdminBedsMenuHandler.class.getDeclaredMethod("teleportFromMenu", Player.class, Player.class,
                OfflinePlayer.class, String.class, AdminBedsMenuHolder.class, Runnable.class);
        teleport.setAccessible(true);
        Runnable onSuccess = () -> {
            adminReturnCount++;
            AdminBedsMenuHandler.openActionMenu(admin.player, adminTarget.id, 0, adminColdPointId);
        };
        if (admin.usesBedrock) {
            var item = new ItemStack(Material.PLAYER_HEAD);
            item.editMeta(meta -> meta.displayName(Component.text("Probe teleport target")));
            inventory.setItem(0, item);
            var delivery = plugin.getBedrockMenus().open(admin.player, inventory, "Probe target list", 47, holder,
                    slot -> null, () -> true, slot -> invokeStaffTeleport(teleport, admin, holder, onSuccess),
                    () -> {}, false, null);
            require(delivery == Delivery.SENT, "sent staff target form");
            forms.respond(admin.id, forms.currentForm(admin.id), "0");
        } else {
            admin.open(inventory);
            invokeStaffTeleport(teleport, admin, holder, onSuccess);
        }
    }

    private void invokeStaffTeleport(Method teleport, TestPlayer admin, AdminBedsMenuHolder holder,
            Runnable onSuccess) {
        try {
            require((boolean) teleport.invoke(null, admin.player, adminTarget.player, adminTarget.player,
                    adminColdPointId, holder, onSuccess), "staff teleport dispatched for the selected target");
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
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
        private boolean abilityImmunity;
        private boolean invisible;
        private boolean pickup = true;
        private boolean gravity = true;
        private boolean allowFlight;
        private boolean flying;
        private float walkSpeed = 0.2f;
        private float flySpeed = 0.1f;
        private int teleports;
        private int asyncTeleports;
        private boolean delayAsyncTeleport;
        private boolean failNextTeleport;
        private boolean skipCooldown;
        private CompletableFuture<Boolean> asyncTeleport;
        private Location asyncDestination;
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
            respawn(skyExpected, defaultSpawn);
        }

        private void respawn(boolean skyExpected, Location ground) {
            var starting = new PlayerRespawnEvent(player, ground.clone(), false, false, false, RespawnReason.DEATH);
            respawns.onPlayerRespawn(starting);
            require(!protectedByMenu(), "protection starts after Paper resets the player");
            location = starting.getRespawnLocation().clone();
            require((location.getY() > ground.getY()) == skyExpected, "sky requires an available choice");
            menus.onPostRespawn(new PlayerPostRespawnEvent(player, location.clone(),
                    false, false, false, RespawnReason.DEATH));
        }

        private void completeAsyncTeleport() {
            require(asyncTeleport != null && !asyncTeleport.isDone(), "an async Paper move is pending");
            location = asyncDestination;
            asyncTeleport.complete(true);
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

        private void assertShield(boolean active) {
            var damage = new EntityDamageEvent(player, EntityDamageEvent.DamageCause.CUSTOM,
                    org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.GENERIC).build(), 2);
            menus.onRespawnDamage(damage);
            var target = new EntityTargetLivingEntityEvent(player, player, EntityTargetEvent.TargetReason.CUSTOM);
            menus.onRespawnTarget(target);
            require(damage.isCancelled() == active && target.isCancelled() == active,
                    "damage and targeting follow the live respawn session");
        }

        private void assertHeld() {
            assertShield(true);
            require(protectedByMenu() && !invulnerable && invisible && !pickup && !gravity && allowFlight && flying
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
            assertShield(false);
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
                        case "hasPermission" -> RustBeds.ADMIN_PERMISSION.equals(args[0])
                                || (skipCooldown && RustBeds.SKIP_COOLDOWN_PERMISSION.equals(args[0]));
                        case "getEffectivePermissions" -> Set.of();
                        case "isOnline", "isConnected" -> online;
                        case "isDead", "isInsideVehicle" -> false;
                        case "getPassengers" -> List.of();
                        case "getOpenInventory" -> view;
                        case "openInventory" -> open((Inventory) args[0]);
                        case "closeInventory" -> { close(InventoryCloseEvent.Reason.PLUGIN); yield null; }
                        case "teleport" -> {
                            teleports++;
                            if (failNextTeleport) {
                                failNextTeleport = false;
                                yield false;
                            }
                            location = ((Location) args[0]).clone();
                            yield true;
                        }
                        case "teleportAsync" -> {
                            asyncTeleports++;
                            if (!delayAsyncTeleport) {
                                yield CompletableFuture.completedFuture(player.teleport((Location) args[0]));
                            }
                            require(asyncTeleport == null || asyncTeleport.isDone(), "only one cold move per player");
                            asyncDestination = ((Location) args[0]).clone();
                            asyncTeleport = new CompletableFuture<>();
                            yield asyncTeleport;
                        }
                        case "isInvulnerable" -> invulnerable || abilityImmunity;
                        case "isMarkedInvulnerable" -> invulnerable;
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
