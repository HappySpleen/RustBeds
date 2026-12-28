package me.happy.rustbeds.utils;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.keys.GameRuleKeys;
import io.papermc.paper.registry.keys.WorldClockKeys;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.BedBlockStore.StrawBedMode;
import me.happy.rustbeds.utils.BedBlockStore.StrawBedUses;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.event.world.TimeSkipEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

import static me.happy.rustbeds.models.BedData.RespawnPointType.STRAW_BED;

public final class StrawBeds implements Listener {
    private static final StackWalker STACK = StackWalker.getInstance();
    private final RustBeds plugin;
    private final BedDestroyedListener destruction;
    private final Map<Key, ClockChange> nightSkips = new HashMap<>();
    private final Map<Key, ClockChange> clockJumps = new HashMap<>();
    private final Map<UUID, MatSleep> sleeping = new HashMap<>();
    // Both admission paths run on the server thread. The first action to claim a use owns
    // it until it commits or is released, including while sleep finalization is queued.
    private final Map<String, Set<Reservation>> reservations = new HashMap<>();
    private final Set<World> protectedWorlds = new HashSet<>();
    private final Set<String> failedWorlds = new HashSet<>();
    private final Map<String, BedBlockStore.ExhaustedStrawBed> exhausted = new HashMap<>();
    private final Set<UUID> offlineWearActors = new HashSet<>();
    private final Set<BedBlockStore.ExhaustedStrawBed> vetoedWear = new HashSet<>();
    private boolean wearReloadPending;
    private StrawBedWakeProtection protection;

    public StrawBeds(RustBeds plugin, BedDestroyedListener destruction) {
        this.plugin = plugin;
        this.destruction = destruction;
        reloadCleanup();
        refreshProtection();
        Bukkit.getScheduler().runTaskTimer(plugin, this::retryExhaustedMats, 1L, 20L);
    }

    public void reloadCleanup() {
        try {
            var mats = plugin.getBedBlockStore().readExhaustedStrawBeds(plugin.getPlayerBedStore().strawBedMode());
            var current = new HashMap<String, BedBlockStore.ExhaustedStrawBed>();
            for (var mat : mats) {
                var previous = exhausted.get(mat.uuid());
                current.put(mat.uuid(), mat.equals(previous) ? previous : mat);
            }
            exhausted.clear();
            exhausted.putAll(current);
            vetoedWear.retainAll(current.values());
            offlineWearActors.clear();
            wearReloadPending = false;
        } catch (SQLException exception) {
            wearReloadPending = true;
            plugin.getLogger().log(Level.WARNING, "Could not load worn-out Straw Beds for cleanup", exception);
        }
    }

    public boolean canProtect(World world) {
        try {
            if (protection == null) {
                protection = new StrawBedWakeProtection();
            }
            protection.install(world, this::isRegistered);
            protectedWorlds.add(world);
            failedWorlds.remove(world.getName());
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            if (failedWorlds.add(world.getName())) {
                plugin.getLogger().log(Level.SEVERE, "Straw Bed registration is unavailable in " + world.getName()
                        + ". RustBeds could not install position-specific wake protection on " + Bukkit.getVersion() + ".",
                        exception);
            }
            return false;
        }
    }

    public void refreshProtection() {
        Bukkit.getWorlds().forEach(this::protectWorldIfNeeded);
    }

    private void protectWorldIfNeeded(World world) {
        try {
            if (plugin.getConfig().getBoolean("straw-beds.enabled") || protectedWorlds.contains(world)
                    || plugin.getBedBlockStore().hasStrawBeds(world.key())) {
                canProtect(world);
            }
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not check for saved Straw Beds in " + world.getName(), exception);
        }
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        protectWorldIfNeeded(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        uninstall(event.getWorld());
    }

    @EventHandler
    public void onResourceReload(ServerResourcesReloadedEvent event) {
        refreshProtection();
    }

    public void close() {
        sleeping.clear();
        reservations.clear();
        Set.copyOf(protectedWorlds).forEach(this::uninstall);
    }

    private void uninstall(World world) {
        protectedWorlds.remove(world);
        try {
            if (protection != null) {
                protection.uninstall(world);
            }
        } catch (ReflectiveOperationException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not restore the original Straw Bed sampler in " + world.getName(),
                    exception);
        }
    }

    private boolean isRegistered(Block block) {
        String uuid = matId(block);
        return uuid != null && hasRegisteredOwner(uuid, block);
    }

    private boolean hasRegisteredOwner(String uuid, Block block) {
        try {
            return plugin.getPlayerBedStore().hasAnyKnownOwner(uuid);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not check Straw Bed ownership at " + block.getLocation(), exception);
            // Preserve a known physical registration if the ownership read is temporarily unavailable.
            return true;
        }
    }

    private static String matId(Block block) {
        return block.getType() == Material.STRAW_BED ? BedsUtils.getRespawnPointUuid(block) : null;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSleepAttempt(PlayerBedEnterEvent event) {
        Player player = event.getPlayer();
        boolean strawBed = event.getBed().getType() == Material.STRAW_BED;
        MatSleep previous = sleeping.get(player.getUniqueId());
        if (previous != null && !previous.reservation.player.isSleeping()) {
            finishSleep(previous);
        }
        if (strawBed && event.getBed().getType() != Material.STRAW_BED) {
            // Finishing a prior wake can remove the same mat before Paper starts this sleep.
            event.setCancelled(true);
            return;
        }
        claimSleep(event);
    }

    private void claimSleep(PlayerBedEnterEvent event) {
        if (event.getBed().getType() != Material.STRAW_BED) {
            return;
        }
        Block head = BedsUtils.getRegistrationPoint(event.getBed(), STRAW_BED);
        String uuid = head == null ? null : matId(head);
        if (uuid == null || !hasRegisteredOwner(uuid, head)) {
            return;
        }
        Player player = event.getPlayer();
        try {
            var uses = plugin.getPlayerBedStore().readStrawBedUses(uuid);
            Reservation reservation = sleeping.containsKey(player.getUniqueId()) ? null
                    : reserve(player, head, uuid, uses, true);
            if (reservation != null) {
                MatSleep sleep = new MatSleep(reservation, event, !head.getWorld().isDayTime());
                sleeping.put(player.getUniqueId(), sleep);
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (event.isCancelled() || !player.isSleeping()) {
                        finishSleep(sleep);
                    }
                });
                return;
            }
            player.sendMessage(ChatColor.RED + (uses != null && uses.sleep() == 0
                    ? plugin.message("straw-bed-sleep-exhausted", "This Straw Bed has no sleep uses left.")
                    : plugin.message("straw-bed-sleep-unavailable", "This Straw Bed is unavailable for sleep right now.")));
        } catch (SQLException exception) {
            PlayerUtils.sendStorageFailure(player, exception);
        }
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onSleepDecision(PlayerBedEnterEvent event) {
        MatSleep sleep = sleeping.get(event.getPlayer().getUniqueId());
        if (sleep != null && sleep.entry == event) {
            if (event.isCancelled()) {
                discardSleep(sleep);
            }
        } else if (!event.isCancelled()) {
            // The preceding registration listener can bind a mat on this very click.
            // Claim its use before Paper starts the newly registered sleep.
            claimSleep(event);
        }
    }

    public Reservation reserveRespawn(Player player, BedData point, String uuid) throws SQLException {
        var location = point.getBedLocation();
        if (location == null || !location.isWorldLoaded()) {
            return null;
        }
        Block head = location.getBlock();
        return head.equals(BedsUtils.getRegistrationPoint(head, STRAW_BED)) && uuid.equals(matId(head))
                ? reserve(player, head, uuid, plugin.getPlayerBedStore().readStrawBedUses(uuid), false)
                : null;
    }

    private Reservation reserve(Player player, Block head, String uuid, StrawBedUses uses, boolean sleep) {
        if (uses == null) {
            return null;
        }
        int remaining = sleep ? uses.sleep() : uses.respawn();
        var held = reservations.getOrDefault(uuid, Set.of());
        if (remaining == 0 || (remaining > 0 && held.stream()
                .filter(use -> uses.mode() == StrawBedMode.JOINT || use.sleep == sleep).count() >= remaining)) {
            return null;
        }
        Reservation reservation = new Reservation(player, head, uuid, uses.mode(), sleep);
        reservations.computeIfAbsent(uuid, ignored -> new HashSet<>()).add(reservation);
        return reservation;
    }

    public boolean blocksModeChange(ConfigurationSection candidate) {
        var mode = StrawBedMode.from(candidate);
        return reservations.values().stream().anyMatch(held -> held.stream().anyMatch(use -> use.mode != mode));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClockChange(ClockTimeSkipEvent event) {
        World world = event instanceof TimeSkipEvent local ? local.getWorld() : Bukkit.getWorlds().stream()
                .filter(candidate -> candidate.getDefaultClock() != null
                        && candidate.getDefaultClock().key().equals(event.getClock().key()))
                .findFirst().orElse(null);
        if (world == null) {
            return;
        }
        ClockChange change = new ClockChange(event, Bukkit.getCurrentTick(), world.getFullTime(event.getClock()),
                event.getSkipAmount());
        if (event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) {
            nightSkips.put(event.getClock().key(), change);
        } else {
            clockJumps.put(event.getClock().key(), change);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNightSkipApproved(ClockTimeSkipEvent event) {
        if (event.getSkipReason() != ClockTimeSkipEvent.SkipReason.NIGHT_SKIP || sleeping.isEmpty()) {
            return;
        }
        ClockChange approved = nightSkips.get(event.getClock().key());
        if (approved != null && approved.event() == event && approved.isApproved()) {
            for (MatSleep sleep : sleeping.values()) {
                if (sleep.startedAtNight && approved.affects(sleep.reservation.head.getWorld())) {
                    sleep.approvedSkip = approved;
                }
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        releaseInterruptedSleep(event.getPlayer());
    }

    @EventHandler
    public void onWearActorJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID actor = player.getUniqueId();
        offlineWearActors.remove(actor);
        if (exhausted.values().stream().noneMatch(mat -> mat.player().equals(actor))) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isConnected()) {
                for (var mat : List.copyOf(exhausted.values())) {
                    if (mat.player().equals(actor)) {
                        breakExhaustedMat(mat, player);
                    }
                }
            }
        });
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        releaseInterruptedSleep(event.getEntity());
    }

    private void releaseInterruptedSleep(Player player) {
        MatSleep sleep = sleeping.get(player.getUniqueId());
        if (sleep == null || sleep.reservation.player != player) {
            return;
        }
        if (sleep.completedWake()) {
            // The wake event can still be in progress. Let finalization verify that Paper woke the player.
            sleep.interrupted = true;
        } else {
            discardSleep(sleep);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBedLeave(PlayerBedLeaveEvent event) {
        Player player = event.getPlayer();
        MatSleep sleep = sleeping.get(player.getUniqueId());
        if (sleep == null || sleep.reservation.player != player || sleep.entry.isCancelled()) {
            return;
        }
        Reservation use = sleep.reservation;
        Block head = use.head;
        if (!head.equals(event.getBed()) && !use.foot.equals(event.getBed())) {
            return;
        }
        World world = head.getWorld();
        var clock = world.getDefaultClock();
        ClockChange skip = clock == null ? null : nightSkips.get(clock.key());
        ClockChange jump = clock == null ? null : clockJumps.get(clock.key());
        boolean uninterrupted = skip == null || !skip.interruptedIn(world);
        boolean rested = sleep.startedAtNight && player.isDeeplySleeping();
        // A sleep plugin can approve a skip, speed up the clock, and reach daylight
        // before Paper's deep-sleep threshold. A later veto of vanilla skipping
        // does not cancel that separate transition.
        boolean reachedDaylight = sleep.approvedSkip != null && sleep.approvedSkip.reachedDaylightIn(world);
        boolean completedSleep = reachedDaylight || (uninterrupted && ((skip != null && skip.wasAppliedIn(world))
                || (rested && world.isDayTime()) || wasGroupWake()));
        // A server can apply a morning clock change and wake a rested player in the
        // same tick. The vanilla day starts at tick 0 even if sky brightness is still low.
        boolean clockAdvanced = uninterrupted && rested && jump != null && jump.wasAppliedIn(world);
        boolean advancedToVanillaDay = clockAdvanced && WorldClockKeys.OVERWORLD.key().equals(clock.key())
                && world.getTime() < 12_000L;
        sleep.leave = event;
        sleep.completed = completedSleep || advancedToVanillaDay || (clockAdvanced && world.isDayTime());
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (sleep.leave == event) {
                finishSleep(sleep);
            }
        });
    }

    private void finishSleep(MatSleep sleep) {
        Reservation use = sleep.reservation;
        Player player = use.player;
        if (sleeping.get(player.getUniqueId()) != sleep) {
            return;
        }
        if (!sleep.entry.isCancelled() && player.isSleeping()) {
            if (sleep.interrupted) {
                discardSleep(sleep);
            } else {
                // A cancelled wake leaves the original sleep in progress.
                sleep.leave = null;
            }
            return;
        }
        sleeping.remove(player.getUniqueId());
        try {
            if (!sleep.entry.isCancelled() && use.head.getWorld().isChunkLoaded(use.head.getX() >> 4, use.head.getZ() >> 4)
                    && use.head.getType() != Material.STRAW_BED) {
                destruction.reconcileStrawBed(use.head, use.uuid);
            } else if (sleep.completedWake()) {
                completeUse(use, 0L);
            }
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not save sleep wear for Straw Bed " + use.uuid, exception);
        } finally {
            use.release();
        }
    }

    private void discardSleep(MatSleep sleep) {
        if (sleeping.remove(sleep.reservation.player.getUniqueId(), sleep)) {
            sleep.reservation.release();
        }
    }

    private static boolean wasGroupWake() {
        // Paper's group wake can complete sleep with no clock change when daylight
        // cycling is disabled. In that case, distinguish it from a manual exit.
        return STACK.walk(frames -> frames
                .dropWhile(frame -> !frame.getClassName().equals("net.minecraft.server.level.ServerPlayer")
                        || !frame.getMethodName().equals("stopSleepInBed"))
                .skip(1).findFirst().filter(caller -> caller.getClassName().equals("net.minecraft.server.level.ServerLevel")
                        && (caller.getMethodName().equals("wakeUpAllPlayers")
                                || caller.getMethodName().startsWith("lambda$wakeUpAllPlayers$"))).isPresent());
    }

    public void completeRespawn(Reservation use) {
        try {
            long seconds = plugin.getConfig().getLong("straw-beds.bed-cooldown");
            long cooldownUntil = seconds == 0 || plugin.hasSkipCooldownPermission(use.player) ? 0
                    : System.currentTimeMillis() + seconds * 1000L;
            completeUse(use, cooldownUntil);
        } catch (SQLException exception) {
            PlayerUtils.sendStorageFailure(use.player, exception);
        } finally {
            use.release();
        }
    }

    private void completeUse(Reservation use, long cooldownUntil) throws SQLException {
        if (!reservations.getOrDefault(use.uuid, Set.of()).contains(use) || !use.matchesMat()) {
            return;
        }
        StrawBedUses uses = plugin.getPlayerBedStore().completeStrawBedUse(
                use.uuid, use.mode, use.sleep, use.player.getUniqueId(), cooldownUntil);
        use.release();
        wearOutIfExhausted(use.head, use.uuid, use.player, uses);
    }

    private void wearOutIfExhausted(Block head, String uuid, Player player, BedBlockStore.StrawBedUses uses) {
        if (uses != null && uses.exhausted()) {
            var mat = new BedBlockStore.ExhaustedStrawBed(head.getWorld().key(), head.getX(), head.getY(), head.getZ(),
                    uuid, player.getUniqueId(), uses.mode());
            exhausted.put(uuid, mat);
            breakExhaustedMat(mat, player);
        }
    }

    private void retryExhaustedMats() {
        if (wearReloadPending) {
            reloadCleanup();
        }
        for (var mat : List.copyOf(exhausted.values())) {
            if (vetoedWear.contains(mat) || !offlineWearActors.contains(mat.player())) {
                breakExhaustedMat(mat, null);
            }
        }
    }

    private void breakExhaustedMat(BedBlockStore.ExhaustedStrawBed mat, Player player) {
        if (!isCurrentWear(mat)) {
            return;
        }
        World world = Bukkit.getWorld(mat.world());
        try {
            // If saving a veto failed, retry only the marker update.
            if (vetoedWear.contains(mat)) {
                resolveWear(mat);
                return;
            }
            if (world == null || !world.isChunkLoaded(mat.x() >> 4, mat.z() >> 4)
                    || reservations.containsKey(mat.uuid())) {
                return;
            }
            Block head = world.getBlockAt(mat.x(), mat.y(), mat.z());
            if (resolveMissingMat(mat, head)) {
                return;
            }
            Bed bed = (Bed) head.getBlockData();
            Block foot = head.getRelative(bed.getFacing().getOppositeFace());
            if (!isLoaded(foot)) {
                return;
            }
            if (!head.equals(BedsUtils.getRegistrationPoint(head, STRAW_BED))) {
                reconcileWear(mat, head);
                return;
            }
            Player actor = player == null ? Bukkit.getPlayer(mat.player()) : player;
            if (actor == null || !actor.isConnected()) {
                offlineWearActors.add(mat.player());
                return;
            }
            plugin.getPlayerBedStore().checkRespawnPointBinding(head, false, mat.uuid());
            var footData = foot.getBlockData();
            boolean allowed = allowWearBreak(head, actor);
            if (!recheckWear(mat, head, foot, bed, footData, allowed) || !actor.isConnected()) {
                return;
            }
            allowed = allowWearBreak(foot, actor);
            if (!recheckWear(mat, head, foot, bed, footData, allowed) || !actor.isConnected()) {
                return;
            }
            foot.setType(Material.AIR, false);
            head.setType(Material.AIR);
            reconcileWear(mat, head);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not finalize wear for Straw Bed " + mat.uuid(), exception);
        }
    }

    private boolean isCurrentWear(BedBlockStore.ExhaustedStrawBed mat) {
        return exhausted.get(mat.uuid()) == mat && plugin.getPlayerBedStore().strawBedMode() == mat.mode();
    }

    private boolean resolveMissingMat(BedBlockStore.ExhaustedStrawBed mat, Block head) throws SQLException {
        if (!mat.uuid().equals(plugin.getBedBlockStore().readUuid(head))) {
            resolveWear(mat);
            return true;
        }
        if (!(head.getBlockData() instanceof Bed bed && bed.getMaterial() == Material.STRAW_BED
                && bed.getPart() == Bed.Part.HEAD)) {
            reconcileWear(mat, head);
            return true;
        }
        return false;
    }

    private boolean recheckWear(BedBlockStore.ExhaustedStrawBed mat, Block head, Block foot, Bed bed,
            BlockData footData, boolean allowed) throws SQLException {
        if (!isCurrentWear(mat) || !isLoaded(head) || resolveMissingMat(mat, head)) {
            return false;
        }
        if (!allowed) {
            Bed current = (Bed) head.getBlockData();
            Block currentFoot = head.getRelative(current.getFacing().getOppositeFace());
            if (isLoaded(currentFoot) && !head.equals(BedsUtils.getRegistrationPoint(head, STRAW_BED))) {
                reconcileWear(mat, head);
                return false;
            }
            vetoedWear.add(mat);
            resolveWear(mat);
            return false;
        }
        // A reshaped mat with the same binding needs fresh approval for its current pair.
        if (!isLoaded(foot) || !bed.equals(head.getBlockData()) || !footData.equals(foot.getBlockData())
                || reservations.containsKey(mat.uuid())) {
            return false;
        }
        plugin.getPlayerBedStore().checkRespawnPointBinding(head, false, mat.uuid());
        return true;
    }

    private static boolean isLoaded(Block block) {
        World world = block.getWorld();
        return Bukkit.getWorld(world.getUID()) == world && world.isChunkLoaded(block.getX() >> 4, block.getZ() >> 4);
    }

    private void resolveWear(BedBlockStore.ExhaustedStrawBed mat) throws SQLException {
        plugin.getBedBlockStore().cancelWearCleanup(mat);
        retireWear(mat);
    }

    public void onDestroyedPointCommitted(PlayerBedStore.DestroyedPoint point) {
        var position = point.position();
        var mat = exhausted.get(point.uuid());
        if (!position.anchor() && mat != null && mat.world().asString().equals(position.world())
                && mat.x() == position.x() && mat.y() == position.y() && mat.z() == position.z()) {
            retireWear(mat);
        }
    }

    private void retireWear(BedBlockStore.ExhaustedStrawBed mat) {
        vetoedWear.remove(mat);
        if (exhausted.remove(mat.uuid(), mat) && offlineWearActors.contains(mat.player())
                && exhausted.values().stream().noneMatch(pending -> pending.player().equals(mat.player()))) {
            offlineWearActors.remove(mat.player());
        }
    }

    private void reconcileWear(BedBlockStore.ExhaustedStrawBed mat, Block head) {
        destruction.reconcileStrawBed(head, mat.uuid());
    }

    private static boolean allowWearBreak(Block block, Player player) {
        if (!new WearBreakEvent(block, player).callEvent()) {
            return false;
        }
        return new WearDestroyEvent(block).callEvent();
    }

    public static final class WearDestroyEvent extends BlockDestroyEvent {
        private WearDestroyEvent(Block block) {
            super(block, Material.AIR.createBlockData(), block.getBlockData(), 0, false);
        }
    }

    public static final class WearBreakEvent extends BlockBreakEvent {
        private WearBreakEvent(Block block, Player player) {
            super(block, player);
            setDropItems(false);
        }
    }

    private record ClockChange(ClockTimeSkipEvent event, int tick, long before, long requestedAmount) {
        boolean affects(World world) {
            var clock = world.getDefaultClock();
            return clock != null && clock.key().equals(event.getClock().key())
                    && (!(event instanceof TimeSkipEvent local) || local.getWorld() == world);
        }

        boolean isCurrentIn(World world) {
            return tick == Bukkit.getCurrentTick() && affects(world);
        }

        boolean isApproved() {
            return !event.isCancelled() && requestedAmount > 0 && event.getSkipAmount() >= requestedAmount;
        }

        boolean reachedDaylightIn(World world) {
            if (!isApproved() || !affects(world)) {
                return false;
            }
            long elapsed = world.getFullTime(event.getClock()) - before;
            return elapsed > 0 && (world.isDayTime() || (elapsed >= event.getSkipAmount()
                    && WorldClockKeys.OVERWORLD.key().equals(event.getClock().key()) && world.getTime() < 12_000L));
        }

        boolean wasAppliedIn(World world) {
            return isCurrentIn(world) && !event.isCancelled() && event.getSkipAmount() > 0
                    && world.getFullTime(event.getClock()) - before >= event.getSkipAmount();
        }

        boolean interruptedIn(World world) {
            if (!isCurrentIn(world)
                    || (!event.isCancelled() && event.getSkipAmount() > 0 && event.getSkipAmount() >= requestedAmount)) {
                return false;
            }
            // A global clock event can belong to another world with the same clock.
            var advanceTime = RegistryAccess.registryAccess().getRegistry(RegistryKey.GAME_RULE)
                    .getOrThrow(GameRuleKeys.ADVANCE_TIME);
            return !Boolean.FALSE.equals(world.getGameRuleValue(advanceTime));
        }
    }

    public final class Reservation {
        private final Player player;
        private final Block head;
        private final Block foot;
        private final String uuid;
        private final StrawBedMode mode;
        private final boolean sleep;

        private Reservation(Player player, Block head, String uuid, StrawBedMode mode, boolean sleep) {
            this.player = player;
            this.head = head;
            foot = head.getRelative(((Bed) head.getBlockData()).getFacing().getOppositeFace());
            this.uuid = uuid;
            this.mode = mode;
            this.sleep = sleep;
        }

        private boolean matchesMat() throws SQLException {
            World world = head.getWorld();
            return Bukkit.getWorld(world.getUID()) == world
                    && world.isChunkLoaded(head.getX() >> 4, head.getZ() >> 4)
                    && world.isChunkLoaded(foot.getX() >> 4, foot.getZ() >> 4)
                    && head.getBlockData() instanceof Bed bed && bed.getMaterial() == Material.STRAW_BED
                    && foot.equals(head.getRelative(bed.getFacing().getOppositeFace()))
                    && head.equals(BedsUtils.getRegistrationPoint(head, STRAW_BED))
                    && uuid.equals(BedsUtils.readRespawnPointUuid(head, false));
        }

        public void release() {
            Set<Reservation> held = reservations.get(uuid);
            if (held != null && held.remove(this) && held.isEmpty()) {
                reservations.remove(uuid);
            }
        }
    }

    private static final class MatSleep {
        private final Reservation reservation;
        private final PlayerBedEnterEvent entry;
        private final boolean startedAtNight;
        private ClockChange approvedSkip;
        private PlayerBedLeaveEvent leave;
        private boolean completed;
        private boolean interrupted;

        private MatSleep(Reservation reservation, PlayerBedEnterEvent entry, boolean startedAtNight) {
            this.reservation = reservation;
            this.entry = entry;
            this.startedAtNight = startedAtNight;
        }

        private boolean completedWake() {
            return completed && leave != null && !leave.isCancelled() && !entry.isCancelled();
        }
    }
}
