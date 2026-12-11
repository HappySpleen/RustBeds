package me.happy.rustbeds;

import me.happy.rustbeds.utils.BedBlockStore.StrawBedUses;
import me.happy.rustbeds.utils.BedBlockStore.StrawBedMode;
import me.happy.rustbeds.utils.BedsUtils;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Exercises the supplied SleepSync plugin's real clock warp on Paper. */
final class SleepSyncChecks implements Listener {
    private final JavaPlugin probe;
    private final RustBeds rustBeds;
    private final World world;
    private final InventoryDragChecks.PaperMenu client;
    private final List<Object> worldPlayers;
    private final Map<UUID, Object> onlinePlayers;
    private final Object nativePlayer;
    private final Method playerTick;
    private final Field valid;
    private final Block mat;
    private String matId;
    private StrawBedUses initialUses;
    private int ticks;
    private int approvedSkips;
    private int vetoedSkips;
    private boolean clockWarped;
    private boolean deeplySleepingAtWake;
    private boolean matPresentAtWake;
    private long timeAtWake;
    private int earlyWakeTick;
    private boolean retrying;
    private BukkitTask task;

    @SuppressWarnings("unchecked")
    private SleepSyncChecks(JavaPlugin probe, RustBeds rustBeds, World world) throws Exception {
        this.probe = probe;
        this.rustBeds = rustBeds;
        this.world = world;
        this.client = new InventoryDragChecks.PaperMenu(world);
        this.nativePlayer = client.player.getClass().getMethod("getHandle").invoke(client.player);
        this.playerTick = nativePlayer.getClass().getMethod("doTick");
        this.valid = nativePlayer.getClass().getField("valid");
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        this.worldPlayers = (List<Object>) level.getClass().getMethod("players").invoke(level);
        Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
        Object playerList = server.getClass().getMethod("getPlayerList").invoke(server);
        this.onlinePlayers = (Map<UUID, Object>) playerList.getClass().getMethod("getPlayersByUUID").invoke(playerList);
        world.addPluginChunkTicket(2, 0, probe);
        world.getBlockAt(36, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(35, 99, 0).setType(Material.STONE, false);
        this.mat = RegistrationQuotaProbe.placeBed(world, 36, Material.STRAW_BED);
    }

    static void run(JavaPlugin probe, RustBeds rustBeds, World world, Consumer<Throwable> finish) {
        try {
            require(Bukkit.getPluginManager().isPluginEnabled("SleepSync"), "SleepSync was enabled");
            new SleepSyncChecks(probe, rustBeds, world).start(finish);
        } catch (Exception | AssertionError | LinkageError failure) {
            finish.accept(failure);
        }
    }

    private void start(Consumer<Throwable> finish) throws Exception {
        require(rustBeds.getConfig().getBoolean("straw-beds.enabled"), "the test config enabled Straw Beds");
        Bukkit.getPluginManager().registerEvents(this, probe);
        worldPlayers.add(nativePlayer);
        onlinePlayers.put(client.player.getUniqueId(), nativePlayer);
        valid.setBoolean(nativePlayer, true);
        nativePlayer.getClass().getMethod("setPos", double.class, double.class, double.class)
                .invoke(nativePlayer, 36.5, 100.0, 1.5);
        enterMat();
        matId = BedsUtils.getRespawnPointUuid(mat);
        initialUses = rustBeds.getPlayerBedStore().readStrawBedUses(matId);
        require(initialUses.sleep() == 1 && initialUses.respawn() == 1, "new Straw Bed started with one use per action");
        task = Bukkit.getScheduler().runTaskTimer(probe, () -> tick(finish), 1L, 1L);
    }

    private void enterMat() throws Exception {
        world.setTime(15000);
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        level.getClass().getMethod("updateSkyBrightness").invoke(level);
        require(client.player.isOnline() && client.player.sleep(mat.getLocation(), false),
                "an online player entered the Straw Bed");
    }

    private void tick(Consumer<Throwable> finish) {
        Throwable failure = null;
        try {
            ticks++;
            playerTick.invoke(nativePlayer);
            clockWarped |= world.getClockRate(world.getDefaultClock()) > 1.0f;
            if (!retrying && earlyWakeTick == 0 && clockWarped) {
                require(client.player.isSleeping() && !world.isDayTime(), "SleepSync's warp began before dawn");
                client.player.wakeup(false);
                earlyWakeTick = ticks;
            }
            if (!retrying && earlyWakeTick > 0 && ticks - earlyWakeTick == 10) {
                require(!client.player.isSleeping() && !world.isDayTime()
                                && initialUses.equals(rustBeds.getPlayerBedStore().readStrawBedUses(matId)),
                        "leaving during SleepSync's warp spent zero uses");
                require(world.getClockRate(world.getDefaultClock()) == 1.0f, "SleepSync stopped its aborted warp");
                ticks = 0;
                retrying = true;
                approvedSkips = 0;
                vetoedSkips = 0;
                clockWarped = false;
                enterMat();
            }
            if (ticks < 220) {
                return;
            }
            require(retrying && approvedSkips > 0 && clockWarped && !client.player.isSleeping(),
                    "SleepSync approved a transition, warped the clock and woke the player after the retry"
                            + " (approved=" + approvedSkips + ", vetoed=" + vetoedSkips + ", warp=" + clockWarped
                            + ", sleeping=" + client.player.isSleeping() + ", time=" + world.getTime() + ")");
            var uses = rustBeds.getPlayerBedStore().readStrawBedUses(matId);
            boolean joint = initialUses.mode() == StrawBedMode.JOINT;
            boolean settled = joint ? uses == null && !rustBeds.getPlayerBedStore().hasAnyKnownOwner(matId)
                    && mat.getType().isAir() && mat.getRelative(BlockFace.WEST).getType().isAir()
                    : new StrawBedUses(0, 1).equals(uses) && mat.getType() == Material.STRAW_BED;
            require(matPresentAtWake && settled,
                    "SleepSync's completed sleep spent the last sleep use (head=" + mat.getType() + ", remaining="
                            + uses + ", time at wake=" + timeAtWake + ", deeply sleeping at wake=" + deeplySleepingAtWake + ")");
            probe.getLogger().info("SleepSync wake at " + timeAtWake + ", deeply sleeping=" + deeplySleepingAtWake
                    + ", cancelled vanilla skips=" + vetoedSkips);
            probe.getLogger().info("SLEEPSYNC_STRAW_BED_PROBE_PASSED");
        } catch (Exception | AssertionError | LinkageError exception) {
            failure = exception;
        }
        task.cancel();
        HandlerList.unregisterAll(this);
        worldPlayers.remove(nativePlayer);
        onlinePlayers.remove(client.player.getUniqueId(), nativePlayer);
        try {
            client.close();
        } catch (Exception exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }
        finish.accept(failure);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void wake(PlayerBedLeaveEvent event) {
        if (event.getPlayer().equals(client.player)) {
            deeplySleepingAtWake = event.getPlayer().isDeeplySleeping();
            timeAtWake = world.getTime();
            matPresentAtWake = mat.getType() == Material.STRAW_BED;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void skip(ClockTimeSkipEvent event) {
        if (event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) {
            if (event.isCancelled()) {
                vetoedSkips++;
            } else {
                approvedSkips++;
            }
        }
    }
}
