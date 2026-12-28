package me.happy.rustbeds;

import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.listeners.PlayerJoinListener;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData.RespawnPointType;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.PendingSpawn;
import me.happy.rustbeds.utils.PluginKeys;
import me.happy.rustbeds.utils.RespawnSafetyUtils;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.InventoryView;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.mvplugins.multiverse.external.paperlib.PaperLib;
import me.happy.rustbeds.utils.TeleportUtils;
import org.mvplugins.multiverse.external.paperlib.environments.Environment;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Runs the real Multiverse API with a simulated player and a controllable teleport result. */
final class TeleportCompletionChecks {
    private final JavaPlugin probe;
    private final RustBeds plugin;
    private final World world;
    private final UUID playerId = UUID.randomUUID();
    private final PersistentDataContainer data;
    private Player player;
    private final Location defaultSpawn;
    private final String defaultRecord;
    private final Location bedSpawn;
    private final String bedId;
    private final Block anchor;
    private final String anchorId;
    private final Method select;
    private Location playerLocation;
    private Location requested;
    private CompletableFuture<Boolean> inFlight;
    private boolean online = true;
    private boolean cancelVanilla = true;
    private int vanillaTeleports;
    private int spawnCommands;
    private long cooldownBeforeObstruction;
    private int previousHorizontalRadius;
    private double previousVerticalRadius;
    private long delayAfterStep = 3L;
    private final AtomicReference<Throwable> callbackFailure = new AtomicReference<>();
    private Runnable restoreTransport = () -> {};

    private TeleportCompletionChecks(JavaPlugin probe, RustBeds plugin, World world) throws Exception {
        this.probe = probe;
        this.plugin = plugin;
        this.world = world;
        data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        player = makePlayer();
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler(priority = EventPriority.LOWEST)
            public void cancelVanillaTeleport(PlayerTeleportEvent event) {
                if (event.getPlayer() == player && cancelVanilla) {
                    event.setCancelled(true);
                }
            }
        }, probe);
        require(world.setSpawnLocation(new Location(world, 80, 101, 8, 137.25f, -24.5f)), "set rotated world spawn");
        defaultSpawn = world.getSpawnLocation();
        require(defaultSpawn.getYaw() == 137.25f && defaultSpawn.getPitch() == -24.5f, "Paper stored world spawn angles");
        defaultRecord = PendingSpawn.fromLocation(defaultSpawn).encode();
        var bed = RegistrationQuotaProbe.placeBed(world, 72);
        world.addPluginChunkTicket(72 >> 4, -1, probe);
        world.addPluginChunkTicket(72 >> 4, 0, probe);
        bedSpawn = bed.getLocation().add(0.5, 0.5625, 0.5);
        playerLocation = bedSpawn.clone();
        PlayerUtils.registerRespawnPoint(player, bed, RespawnPointType.BED);
        bedId = BedsUtils.getRespawnPointUuid(bed);

        anchor = RegistrationQuotaProbe.placeAnchor(world, 76);
        chargeAnchor(3);
        playerLocation = anchor.getLocation().add(0.5, 1, 0.5);
        PlayerUtils.registerRespawnPoint(player, anchor, RespawnPointType.ANCHOR);
        anchorId = BedsUtils.getRespawnPointUuid(anchor);
        require(bedId != null && anchorId != null, "registered both test points");

        plugin.getConfig().set("bed-cooldown", 60L);
        plugin.getConfig().set("command-on-spawn", "rustbeds-probe-spawn");
        plugin.getConfig().set("run-command-as-player", false);
        probe.getCommand("rustbeds-probe-spawn").setExecutor((sender, command, label, args) -> {
            require(defaultSpawn.equals(playerLocation), "spawn command ran at the rotated destination");
            spawnCommands++;
            return true;
        });
        select = RespawnMenuHandler.class.getDeclaredMethod("trySavedPoint", Player.class,
                String.class, boolean.class, boolean.class);
        select.setAccessible(true);
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        try {
            var checks = new TeleportCompletionChecks(probe, plugin, world);
            var steps = new ArrayDeque<Step>(List.of(
                    checks::vanillaCancelled, checks::verifyVanillaCancellation, checks::verifyVanillaRecovery,
                    checks::nativeMultiverseSuccess, checks::verifyNativeMultiverseSuccess,
                    checks::delayedBedFailure, checks::verifyBedStillPending, checks::verifyDefaultStillPending,
                    checks::verifyDefaultFailure, checks::recoverAfterDefaultFailure, checks::verifyDelayedRecovery,
                    checks::delayedBedSuccess, checks::completeBedSuccess,
                    checks::delayedAnchorSuccess, checks::replaceAnchorBeforeArrival, checks::verifyMatchingAnchorCharge,
                    checks::startUnansweredDefault, checks::verifyUnansweredDefault,
                    checks::disconnectDuringDefault, checks::rejoinWithOldAttempt, checks::verifyRejoinedArrival,
                    checks::exceptionalSelectedMove, checks::failExceptionally, checks::verifyExceptionRecovery,
                    checks::obstructBedAfterSelection, checks::verifyDispatchRevalidation));
            checks.runStep(steps, finish);
        } catch (Exception | AssertionError | LinkageError failure) {
            finish.accept(failure);
        }
    }

    private void runStep(ArrayDeque<Step> steps, Consumer<Throwable> finish) {
        Throwable failure = callbackFailure.get();
        if (failure != null) {
            finishStage(finish, failure);
            return;
        }
        try {
            Step next = steps.pollFirst();
            if (next == null) {
                finishStage(finish, null);
                return;
            }
            next.run();
            Bukkit.getScheduler().runTaskLater(probe, () -> runStep(steps, finish), delayAfterStep);
            delayAfterStep = 3L;
        } catch (Exception | AssertionError | LinkageError stepFailure) {
            callbackFailure.compareAndSet(null, stepFailure);
            finishStage(finish, callbackFailure.get());
        }
    }

    private void finishStage(Consumer<Throwable> finish, Throwable failure) {
        try {
            restoreTransport.run();
        } catch (RuntimeException | AssertionError | LinkageError cleanupFailure) {
            if (failure == null) {
                failure = cleanupFailure;
            } else {
                failure.addSuppressed(cleanupFailure);
            }
        } finally {
            if (inFlight != null) {
                TeleportUtils.forget(player);
                inFlight.complete(false);
            }
        }
        if (failure == null) {
            probe.getLogger().info("TELEPORT_COMPLETION_PROBE_PASSED");
        }
        finish.accept(failure);
    }

    private void vanillaCancelled() throws Exception {
        plugin.getConfig().set("teleport-provider", "vanilla");
        pendingRespawn();
        select(bedId);
    }

    private void verifyVanillaCancellation() throws Exception {
        require(vanillaTeleports == 2 && defaultSpawn.equals(requested), "vanilla cancellation used saved fallback");
        require(pending() && cooldown() == 0 && spawnCommands == 0, "vanilla cancellation committed nothing");
        cancelVanilla = false;
        join();
    }

    private void verifyVanillaRecovery() {
        require(!pending() && spawnCommands == 1, "successful vanilla recovery cleared pending and ran command");
    }

    private void nativeMultiverseSuccess() {
        plugin.getConfig().set("teleport-provider", "multiverse");
        pendingRespawn();
        join();
    }

    private void verifyNativeMultiverseSuccess() {
        require(!pending() && spawnCommands == 2, "Multiverse delivered the original world-spawn rotation");
    }

    private void delayedBedFailure() throws Exception {
        // PaperLib may use a synchronous transport on newer version strings. Exercise the real
        // Multiverse completion chain with a future whose result the test can delay on any Paper build.
        restoreTransport = controlMultiverse(
                (actor, location) -> actor == player ? delayedTeleport(location) : null,
                failure -> callbackFailure.compareAndSet(null, failure));
        pendingRespawn();
        select(bedId);
    }

    // A null decision leaves the request with the original PaperLib transport.
    static Runnable controlMultiverse(BiFunction<Player, Location, CompletableFuture<Boolean>> move,
            Consumer<Throwable> fail) throws ReflectiveOperationException {
        var environment = PaperLib.getEnvironment();
        var field = Environment.class.getDeclaredField("asyncTeleportHandler");
        field.setAccessible(true);
        var original = field.get(environment);
        Object controlled = Proxy.newProxyInstance(field.getType().getClassLoader(),
                new Class<?>[] {field.getType()}, (proxy, method, args) -> {
                    if (method.getName().equals("teleportAsync") && args[0] instanceof Player actor) {
                        try {
                            var result = move.apply(actor, (Location) args[1]);
                            if (result != null) {
                                return result;
                            }
                        } catch (RuntimeException | AssertionError | LinkageError failure) {
                            fail.accept(failure);
                            return CompletableFuture.completedFuture(false);
                        }
                    }
                    try {
                        return method.invoke(original, args);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
        field.set(environment, controlled);
        return () -> {
            try {
                field.set(environment, original);
            } catch (IllegalAccessException exception) {
                throw new AssertionError(exception);
            }
        };
    }

    private void verifyBedStillPending() throws Exception {
        require(inFlight != null && pending() && cooldown() == 0 && spawnCommands == 2,
                "delayed selected teleport committed nothing before completion");
        var attempt = inFlight;
        inFlight = null;
        Thread.ofVirtual().start(() -> attempt.complete(false)).join();
    }

    private void verifyDefaultStillPending() {
        require(inFlight != null && defaultSpawn.equals(requested) && pending() && spawnCommands == 2,
                "selected failure fell back to original spawn without running command");
        complete(false);
    }

    private void verifyDefaultFailure() throws Exception {
        require(pending() && cooldown() == 0 && spawnCommands == 2, "delayed default failure kept recovery state");
        RespawnMenuHandler.openCommandMenu(player);
    }

    private void recoverAfterDefaultFailure() {
        require(inFlight != null && defaultSpawn.equals(requested), "/beds retried the same rotated spawn");
        complete(true);
    }

    private void verifyDelayedRecovery() {
        require(!pending() && spawnCommands == 3, "delayed default success ran spawn command exactly once");
    }

    private void delayedBedSuccess() throws Exception {
        pendingRespawn();
        select(bedId);
    }

    private void completeBedSuccess() throws Exception {
        var updated = plugin.getPlayerBedStore().loadPlayerBeds(playerId);
        updated.getPlayerBedData().get(bedId).setBedName("Renamed in flight");
        require(plugin.getPlayerBedStore().savePlayerBeds(playerId, updated), "saved concurrent rename");
        complete(true);
        var bed = plugin.getPlayerBedStore().readOwnedPoint(playerId, bedId);
        require(!pending() && bed.getBedCooldown() > System.currentTimeMillis() && spawnCommands == 3,
                "selected bed success committed cooldown and skipped the default-spawn command");
        require("Renamed in flight".equals(bed.getBedName()), "cooldown write preserved the concurrent rename");
    }

    private void delayedAnchorSuccess() throws Exception {
        pendingRespawn();
        select(anchorId);
    }

    private void replaceAnchorBeforeArrival() throws Exception {
        require(pending() && charges() == 3, "anchor charge stays untouched while arrival is pending");
        new BedDestroyedListener(plugin).onBlockBreak(new BlockBreakEvent(anchor, player));
        anchor.setType(Material.AIR, false);
        anchor.setType(Material.RESPAWN_ANCHOR, false);
        chargeAnchor(3);
        playerLocation = anchor.getLocation().add(0.5, 1, 0.5);
        PlayerUtils.registerRespawnPoint(player, anchor, RespawnPointType.ANCHOR);
        String replacementId = BedsUtils.getRespawnPointUuid(anchor);
        require(replacementId != null && !replacementId.equals(anchorId), "replacement anchor registered separately");
        complete(true);
        require(!pending() && charges() == 3 && spawnCommands == 3, "arrival did not charge a replacement anchor");
        pendingRespawn();
        select(replacementId);
    }

    private void verifyMatchingAnchorCharge() {
        require(pending() && charges() == 3, "matching anchor still uncharged before arrival");
        complete(true);
        require(!pending() && charges() == 2 && spawnCommands == 3, "matching anchor charged once after arrival");
    }

    private void disconnectDuringDefault() {
        pendingRespawn();
        join();
    }

    private void startUnansweredDefault() {
        pendingRespawn();
        join();
        delayAfterStep = 105L;
    }

    private void verifyUnansweredDefault() {
        var unanswered = inFlight;
        require(unanswered != null && pending() && spawnCommands == 3, "missing Multiverse callback kept recovery pending");
        RespawnMenuHandler.openCommandMenu(player);
        require(inFlight == unanswered, "unanswered Multiverse move blocked a competing default move");
        complete(false);
        require(pending() && spawnCommands == 3, "late Multiverse failure left the pending spawn retryable");
    }

    private void rejoinWithOldAttempt() {
        require(inFlight != null && pending(), "default teleport awaiting completion at disconnect");
        var oldAttempt = inFlight;
        inFlight = null;
        online = false;
        new RespawnMenuHandler(plugin).onQuit(new PlayerQuitEvent(player, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        player = makePlayer();
        online = true;
        join();
        oldAttempt.complete(true);
        require(pending() && spawnCommands == 3, "completion from the old connection committed nothing");
    }

    private void verifyRejoinedArrival() {
        require(inFlight != null && defaultSpawn.equals(requested), "rejoin retried the original default");
        complete(true);
        require(!pending() && spawnCommands == 4, "current connection completed recovery");
    }

    private void exceptionalSelectedMove() throws Exception {
        pendingRespawn();
        select(BedsUtils.getRespawnPointUuid(anchor));
    }

    private void failExceptionally() {
        require(inFlight != null && pending() && charges() == 2, "exception probe reached the anchor provider");
        var attempt = inFlight;
        inFlight = null;
        attempt.completeExceptionally(new IllegalStateException("Injected Multiverse transport failure"));
    }

    private void verifyExceptionRecovery() {
        require(inFlight != null && defaultSpawn.equals(requested) && pending() && charges() == 2,
                "terminal Multiverse exception permitted the default move and preserved anchor charges");
        complete(true);
        require(!pending() && spawnCommands == 5, "exception recovery confirmed the default destination once");
    }

    private void obstructBedAfterSelection() throws Exception {
        plugin.getConfig().set("teleport-provider", "vanilla");
        previousHorizontalRadius = plugin.getSafeLocationHorizontalRadiusBlocks();
        previousVerticalRadius = plugin.getSafeLocationVerticalRadiusBlocks();
        plugin.getConfig().set("safe-location-search.horizontal-radius-blocks", 0);
        plugin.getConfig().set("safe-location-search.vertical-radius-blocks", 0.0);
        var points = plugin.getPlayerBedStore().loadPlayerBeds(playerId);
        var bed = points.getPlayerBedData().get(bedId);
        bed.setBedCooldown(0L);
        require(plugin.getPlayerBedStore().savePlayerBeds(playerId, points), "reset cooldown for obstruction probe");
        require(RespawnSafetyUtils.hasSafeRespawnLocation(bed.getBedLocation(), bed.getSpawnLocation()),
                "bed passed the menu's eligibility predicate before selection");
        cooldownBeforeObstruction = bed.getBedCooldown();
        pendingRespawn();
        select(bedId);
        bedSpawn.clone().add(0, 1, 0).getBlock().setType(Material.STONE, false);
    }

    private void verifyDispatchRevalidation() throws Exception {
        require(!pending() && spawnCommands == 6 && defaultSpawn.equals(playerLocation),
                "final teleport revalidated the obstruction and used the original default spawn");
        require(cooldown() == cooldownBeforeObstruction, "obstruction did not consume a new cooldown");
        bedSpawn.clone().add(0, 1, 0).getBlock().setType(Material.AIR, false);
        plugin.getConfig().set("safe-location-search.horizontal-radius-blocks", previousHorizontalRadius);
        plugin.getConfig().set("safe-location-search.vertical-radius-blocks", previousVerticalRadius);
    }

    private Player makePlayer() {
        boolean[] connected = {true};
        var top = Bukkit.createInventory(null, 9);
        var view = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {InventoryView.class},
                (proxy, method, args) -> method.getName().equals("getTopInventory") ? top : null);
        return (Player) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> playerId;
                    case "getName" -> "TeleportProbe";
                    case "isOnline", "isConnected" -> {
                        connected[0] &= online;
                        yield connected[0];
                    }
                    case "getWorld" -> world;
                    case "getLocation" -> playerLocation.clone();
                    case "getPersistentDataContainer" -> data;
                    case "getOpenInventory" -> view;
                    case "getEffectivePermissions" -> Set.of();
                    case "hasPermission", "isInsideVehicle" -> false;
                    case "getPassengers" -> List.of();
                    case "teleport" -> {
                        requested = ((Location) args[0]).clone();
                        vanillaTeleports++;
                        var event = new PlayerTeleportEvent(player, playerLocation.clone(), requested.clone(),
                                PlayerTeleportEvent.TeleportCause.PLUGIN);
                        Bukkit.getPluginManager().callEvent(event);
                        if (!event.isCancelled()) {
                            playerLocation = event.getTo().clone();
                        }
                        yield !event.isCancelled();
                    }
                    case "teleportAsync" -> CompletableFuture.completedFuture(
                            player.teleport((Location) args[0]));
                    case "sendMessage" -> null;
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private CompletableFuture<Boolean> delayedTeleport(Location location) {
        require(inFlight == null, "only one live teleport per connection");
        requested = location.clone();
        inFlight = new CompletableFuture<>();
        return inFlight;
    }

    private void complete(boolean success) {
        require(inFlight != null, "an attempt is awaiting a result");
        var attempt = inFlight;
        inFlight = null;
        if (success) {
            playerLocation = requested.clone();
        }
        attempt.complete(success);
    }

    private void select(String pointId) throws Exception {
        select.invoke(null, player, pointId, false, false);
    }

    private void join() {
        new PlayerJoinListener(plugin).onPlayerJoinEvent(new PlayerJoinEvent(player, (Component) null));
    }

    private long cooldown() throws Exception {
        return plugin.getPlayerBedStore().readOwnedPoint(playerId, bedId).getBedCooldown();
    }

    private void chargeAnchor(int charges) {
        RespawnAnchor anchorData = (RespawnAnchor) anchor.getBlockData();
        anchorData.setCharges(charges);
        anchor.setBlockData(anchorData, false);
    }

    private int charges() {
        return ((RespawnAnchor) anchor.getBlockData()).getCharges();
    }

    private void pendingRespawn() {
        data.set(PluginKeys.spawnLoc(), PersistentDataType.STRING, defaultRecord);
        playerLocation = defaultSpawn.clone().add(0, 200, 0);
    }

    private boolean pending() {
        return defaultRecord.equals(data.get(PluginKeys.spawnLoc(), PersistentDataType.STRING));
    }

    @FunctionalInterface
    private interface Step {
        void run() throws Exception;
    }
}
