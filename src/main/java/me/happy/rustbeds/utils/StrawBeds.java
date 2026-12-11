package me.happy.rustbeds.utils;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.keys.GameRuleKeys;
import io.papermc.paper.registry.keys.WorldClockKeys;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.event.world.TimeSkipEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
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
    private final Set<World> protectedWorlds = new HashSet<>();
    private final Set<String> failedWorlds = new HashSet<>();
    private final Set<BedBlockStore.ExhaustedStrawBed> exhausted = new HashSet<>();
    private StrawBedWakeProtection protection;

    public StrawBeds(RustBeds plugin, BedDestroyedListener destruction) {
        this.plugin = plugin;
        this.destruction = destruction;
        reloadCleanup();
        refreshProtection();
        Bukkit.getScheduler().runTaskTimer(plugin, this::retryExhaustedMats, 1L, 20L);
    }

    public void reloadCleanup() {
        exhausted.clear();
        try {
            exhausted.addAll(plugin.getBedBlockStore().readExhaustedStrawBeds(plugin.getPlayerBedStore().strawBedMode()));
        } catch (SQLException exception) {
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
        Block block = event.getBed();
        String uuid = matId(block);
        if (uuid == null || !hasRegisteredOwner(uuid, block)) {
            return;
        }
        Player player = event.getPlayer();
        try {
            var uses = plugin.getPlayerBedStore().readStrawBedUses(uuid);
            if (uses != null && (uses.sleep() == -1 || (uses.sleep() > 0
                    && (uses.mode() == BedBlockStore.StrawBedMode.SEPARATE
                            || RespawnMenuHandler.countStrawBedReservations(uuid) < uses.sleep())))) {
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

    public long countCompletedSleeps(String uuid) {
        return sleeping.values().stream().filter(sleep -> uuid.equals(sleep.uuid) && sleep.maySpendUse()).count();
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
                if (sleep.startedAtNight && approved.affects(sleep.head.getWorld())) {
                    sleep.approvedSkip = approved;
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBedEnter(PlayerBedEnterEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        sleeping.remove(playerId);
        if (event.getBed().getType() == Material.STRAW_BED) {
            Block head = BedsUtils.getRegistrationPoint(event.getBed(), STRAW_BED);
            String uuid = head == null ? null : matId(head);
            if (uuid != null && hasRegisteredOwner(uuid, head)) {
                sleeping.put(playerId, new MatSleep(head, uuid, !head.getWorld().isDayTime()));
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        sleeping.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent event) {
        sleeping.remove(event.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBedLeave(PlayerBedLeaveEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        MatSleep sleep = sleeping.get(playerId);
        if (sleep == null) {
            return;
        }
        Block head = sleep.head;
        String uuid = sleep.uuid;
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
        if (completedSleep || advancedToVanillaDay || (clockAdvanced && world.isDayTime())) {
            sleep.completion = event;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (event.isCancelled() || player.isSleeping() || sleeping.get(playerId) != sleep) {
                return;
            }
            sleeping.remove(playerId);
            if (head.getType() != Material.STRAW_BED) {
                // An unregistered mat can still have a physical wear record after /beds remove.
                destruction.reconcileStrawBed(head, uuid);
            } else if (sleep.maySpendUse() && player.isConnected() && uuid.equals(matId(head))
                    && hasRegisteredOwner(uuid, head)) {
                try {
                    wearOutIfExhausted(head, uuid, player,
                            plugin.getPlayerBedStore().completeStrawBedSleep(uuid, playerId));
                } catch (SQLException exception) {
                    plugin.getLogger().log(Level.WARNING, "Could not save sleep wear for Straw Bed " + uuid, exception);
                }
            }
        });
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

    public void completeRespawn(Player player, BedData point, String uuid) {
        var location = point.getBedLocation();
        if (location == null || !location.isWorldLoaded()) {
            return;
        }
        Block head = location.getBlock();
        if (!uuid.equals(matId(head))) {
            return;
        }
        long seconds = plugin.getConfig().getLong("straw-beds.bed-cooldown");
        long cooldownUntil = seconds == 0 || plugin.hasSkipCooldownPermission(player) ? 0
                : System.currentTimeMillis() + seconds * 1000L;
        try {
            wearOutIfExhausted(head, uuid, player, plugin.getPlayerBedStore().completeStrawBedRespawn(
                    uuid, player.getUniqueId(), cooldownUntil));
        } catch (SQLException exception) {
            PlayerUtils.sendStorageFailure(player, exception);
        }
    }

    private void wearOutIfExhausted(Block head, String uuid, Player player, BedBlockStore.StrawBedUses uses) {
        if (uses != null && uses.exhausted()) {
            var mat = new BedBlockStore.ExhaustedStrawBed(head.getWorld().key(), head.getX(), head.getY(), head.getZ(),
                    uuid, player.getUniqueId());
            exhausted.add(mat);
            if (breakExhaustedMat(mat, player)) {
                exhausted.remove(mat);
            }
        }
    }

    private void retryExhaustedMats() {
        for (var mat : Set.copyOf(exhausted)) {
            if (exhausted.contains(mat) && breakExhaustedMat(mat, Bukkit.getPlayer(mat.player()))) {
                exhausted.remove(mat);
            }
        }
    }

    private boolean breakExhaustedMat(BedBlockStore.ExhaustedStrawBed mat, Player player) {
        World world = Bukkit.getWorld(mat.world());
        if (world == null || !world.isChunkLoaded(mat.x() >> 4, mat.z() >> 4)
                || sleeping.values().stream().anyMatch(sleep -> mat.uuid().equals(sleep.uuid))) {
            return false;
        }
        Block head = world.getBlockAt(mat.x(), mat.y(), mat.z());
        try {
            // Compare the binding before touching either half, including when retrying after a restart.
            if (!mat.uuid().equals(BedsUtils.readRespawnPointUuid(head, false))) {
                return true;
            }
            if (head.getType() == Material.STRAW_BED && head.getBlockData() instanceof Bed bed
                    && bed.getPart() == Bed.Part.HEAD) {
                Block foot = head.getRelative(bed.getFacing().getOppositeFace());
                if (player == null || !world.isChunkLoaded(foot.getX() >> 4, foot.getZ() >> 4)) {
                    return false;
                }
                if (head.equals(BedsUtils.getRegistrationPoint(head, STRAW_BED))) {
                    if (!allowWearBreak(head, player) || !allowWearBreak(foot, player)) {
                        plugin.getBedBlockStore().cancelWearCleanup(mat.uuid());
                        return true;
                    }
                    // Protection handlers can change the blocks. Recheck the original pair and
                    // binding before either write, then remove both halves without block loot.
                    if (!exhausted.contains(mat) || !mat.uuid().equals(matId(head)) || !bed.equals(head.getBlockData())
                            || !head.equals(BedsUtils.getRegistrationPoint(head, STRAW_BED))) {
                        return true;
                    }
                    foot.setType(Material.AIR, false);
                    head.setType(Material.AIR);
                }
            }
            destruction.reconcileStrawBed(head, mat.uuid());
            return true;
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not finalize wear for Straw Bed " + mat.uuid(), exception);
            return false;
        }
    }

    private static boolean allowWearBreak(Block block, Player player) {
        if (!new WearBreakEvent(block, player).callEvent()) {
            return false;
        }
        return new BlockDestroyEvent(block, Material.AIR.createBlockData(), block.getBlockData(), 0, false).callEvent();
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

    private static final class MatSleep {
        private final Block head;
        private final String uuid;
        private final boolean startedAtNight;
        private ClockChange approvedSkip;
        private PlayerBedLeaveEvent completion;

        private MatSleep(Block head, String uuid, boolean startedAtNight) {
            this.head = head;
            this.uuid = uuid;
            this.startedAtNight = startedAtNight;
        }

        private boolean maySpendUse() {
            return completion != null && !completion.isCancelled();
        }
    }
}
