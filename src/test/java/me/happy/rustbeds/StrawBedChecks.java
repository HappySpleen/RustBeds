package me.happy.rustbeds;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.ShareInvite;
import me.happy.rustbeds.utils.BedBlockStore.StrawBedUses;
import me.happy.rustbeds.utils.BedBlockStore.StrawBedMode;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PlayerBedStore.DestroyedPoint;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.StrawBeds;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameRule;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static io.papermc.paper.block.bed.BedRuleResult.ALLOWED;
import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class StrawBedChecks implements Listener {
    private final JavaPlugin probe;
    private final RustBeds plugin;
    private final World world;
    private final InventoryDragChecks.PaperMenu first;
    private final InventoryDragChecks.PaperMenu second;
    private final Object level;
    private final List<Object> nativePlayers;
    private final Field sleepCounter;
    private final Map<String, Object> settings;
    private final boolean exclusive;
    private final boolean sharing;
    private final long fullTime;
    private final Integer sleepingPercentage;
    private final Boolean advancesTime;
    private final ArrayDeque<Step> steps;
    private boolean cancelSkip;
    private boolean shortenSkip;
    private int nightSkips;
    private int skipsBeforePausedSleep;
    private Block unlimited;
    private Block sleepMat;
    private Block respawnMat;
    private String unlimitedId;
    private String sleepId;
    private String respawnId;
    private long cooldown;
    private ShareInvite remainingInvite;
    private String replacementId;
    private String dawnId;
    private String oneUseId;
    private boolean repeatLeaveEvent;
    private boolean deniedManualBreak;
    private boolean denySleepEntry;
    private Block protectedMat;
    private Block mixedMat;
    private String mixedId;
    private String legacyId;
    private String legacyZeroId;
    private boolean vetoWearRemoval;
    private Block changedMat;
    private String changedId;
    private Block naturalMat;
    private String naturalId;
    private ParkedWear destroyedWear;
    private ParkedWear remainingWear;
    private ParkedWear lastOfflineWear;
    private InventoryDragChecks.PaperMenu returningWearActor;
    private final List<Block> returnedWearBreaks = new ArrayList<>();
    private final List<Block> returnedWearDestructions = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private StrawBedChecks(JavaPlugin probe, RustBeds plugin, World world) throws Exception {
        this.probe = probe;
        this.plugin = plugin;
        this.world = world;
        settings = plugin.getConfig().getConfigurationSection("straw-beds").getValues(false);
        exclusive = plugin.getConfig().getBoolean("exclusive-bed");
        sharing = plugin.getConfig().getBoolean("bed-sharing");
        fullTime = world.getFullTime();
        sleepingPercentage = world.getGameRuleValue(GameRule.PLAYERS_SLEEPING_PERCENTAGE);
        advancesTime = world.getGameRuleValue(GameRule.DO_DAYLIGHT_CYCLE);
        first = new InventoryDragChecks.PaperMenu(world);
        second = new InventoryDragChecks.PaperMenu(world);
        level = world.getClass().getMethod("getHandle").invoke(world);
        nativePlayers = (List<Object>) level.getClass().getMethod("players").invoke(level);
        sleepCounter = Class.forName("net.minecraft.world.entity.player.Player").getDeclaredField("sleepCounter");
        sleepCounter.setAccessible(true);
        steps = new ArrayDeque<>(List.of(this::registerAndCheckQuotas, this::startCancelledSkip,
                this::checkCancelledSkip, this::startShortenedSkip, this::checkShortenedSkip,
                this::startFirstNight, this::checkFirstNight, this::checkSharingAndRespawnWear,
                this::startFinalSleep, this::checkFinalSleep, this::checkRespawnExhaustion,
                this::checkFirstSleepAfterRespawns, this::checkLastSleepAfterRespawns, this::checkReplacement,
                this::replaceDuringSleep, this::checkReplacementAfterWake,
                this::startDawnSleep, this::tickDawnSleeper, this::checkDawnExhaustion,
                this::startPersistenceSleep, this::checkPersistenceSleep,
                this::startOneUseNativeSleep, this::checkOneUseNativeSleep,
                this::leaveAfterClockAdvanceAtNight, this::checkClockAdvanceAtNight,
                this::wakeAfterClockAdvance, this::checkOneUseClockAdvance,
                this::startJointSleep, this::checkJointSleep, this::startJointMixed, this::checkJointMixed,
                this::startJointUnlimited, this::checkJointUnlimited, this::startProtectedJointSleep,
                this::checkProtectedJointSleep, this::checkReentrantWear, this::checkReshapedRetry,
                this::checkNativeDestruction, this::verifyNativeDestruction,
                this::parkWearForNativeDestruction, this::failNativeWearCleanup, this::retryNativeWearCleanup,
                this::returnOriginalWearActor, this::verifyReturnedWear, this::checkModeSwitches));
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> completion) {
        try {
            var checks = new StrawBedChecks(probe, plugin, world);
            Bukkit.getPluginManager().registerEvents(checks, probe);
            checks.next(completion);
        } catch (Exception | LinkageError failure) {
            completion.accept(failure);
        }
    }

    private void next(Consumer<Throwable> completion) {
        Throwable failure = null;
        try {
            Step step = steps.poll();
            if (step != null) {
                step.run();
                Bukkit.getScheduler().runTaskLater(probe, () -> next(completion), 3L);
                return;
            }
        } catch (Exception | AssertionError | LinkageError exception) {
            failure = exception;
        }
        try {
            HandlerList.unregisterAll(this);
            if (returningWearActor != null) {
                returningWearActor.close();
            }
            nativePlayers.remove(handle(first.player));
            nativePlayers.remove(handle(second.player));
            updateSleepStatus();
            first.close();
            second.close();
            world.setGameRule(GameRule.PLAYERS_SLEEPING_PERCENTAGE, sleepingPercentage);
            world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, advancesTime);
            world.setFullTime(fullTime);
            for (int chunk = 43; chunk <= 53; chunk++) {
                world.removePluginChunkTicket(chunk, 0, probe);
            }
            plugin.getConfig().createSection("straw-beds", settings);
            plugin.getPlayerBedStore().applyStrawBedMode(plugin.getConfig());
            plugin.getConfig().set("exclusive-bed", exclusive);
            plugin.getConfig().set("bed-sharing", sharing);
        } catch (Exception exception) {
            if (failure == null) {
                failure = exception;
            } else {
                failure.addSuppressed(exception);
            }
        }
        completion.accept(failure);
    }

    private void registerAndCheckQuotas() throws Exception {
        require(!plugin.getConfig().getBoolean("straw-beds.enabled"), "Straw Beds default off on upgrade");
        Block vanilla = straw(704);
        setNight();
        require(BedsUtils.getRespawnPointUuid(vanilla) == null, "unregistered straw has no UUID");
        sleep(first.player, vanilla);
        first.player.wakeup(false);
        require(vanilla.getType().isAir() && vanilla.getRelative(BlockFace.WEST).getType().isAir(),
                "native wake destroys both halves of an unregistered Straw Bed");
        plugin.getConfig().set("straw-beds.enabled", true);
        plugin.getConfig().set("straw-beds.max-beds", 1);
        plugin.getConfig().set("straw-beds.bed-cooldown", 33);
        plugin.getConfig().set("exclusive-bed", false);
        Block deployed = deployMat(first.player);
        String deployedId = BedsUtils.getRespawnPointUuid(deployed);
        require(deployedId != null && owned(first.player, deployedId).isStrawBed()
                        && uses(deployedId).equals(new StrawBedUses(-1, -1)),
                "native item placement immediately registers the Straw Bed");
        useBed(first.player, deployed);
        require(first.player.isSleeping(), "the player can sleep in a freshly deployed registered mat");
        first.player.wakeup(false);
        require(deployed.getType() == Material.STRAW_BED && deployedId.equals(BedsUtils.getRespawnPointUuid(deployed)),
                "native wake preserves the Straw Bed registered by placement");
        require(first.player.breakBlock(deployed) && owned(first.player, deployedId) == null,
                "native block break removes the deployed mat and frees the registration slot");
        unlimited = straw(708);
        setTime(6000);
        useBed(first.player, unlimited.getRelative(BlockFace.WEST));
        require(!first.player.isSleeping(), "native daytime right-click registers without starting sleep");
        unlimitedId = requireMat(unlimited, first.player, new StrawBedUses(-1, -1));
        setNight();
        Block ordinary = RegistrationQuotaProbe.placeBed(world, 712);
        RegistrationInteractionChecks.bedEnter(first.player, ordinary, ALLOWED).callEvent();
        require(BedsUtils.getRespawnPointUuid(ordinary) != null, "a Straw Bed does not use a normal bed slot");
        Block denied = straw(716);
        RegistrationInteractionChecks.bedEnter(first.player, denied, ALLOWED).callEvent();
        require(BedsUtils.getRespawnPointUuid(denied) == null, "separate Straw Bed quota rejects an extra mat");
        sleep(first.player, denied);
        first.player.wakeup(false);
        require(denied.getType().isAir(), "an unregistered mat still breaks while the positional protection is installed");
        completeRespawn(first.player, unlimitedId);
        cooldown = owned(first.player, unlimitedId).getBedCooldown();
        require(cooldown > System.currentTimeMillis() + 29000 && cooldown < System.currentTimeMillis() + 35000,
                "the Straw Bed uses its 33 second respawn cooldown");
        require(uses(unlimitedId).equals(new StrawBedUses(-1, -1)), "unlimited respawn leaves both counters unchanged");
        plugin.getConfig().set("straw-beds.max-beds", 3);
        plugin.getConfig().set("straw-beds.sleep-use-limit", 2);
        plugin.getConfig().set("straw-beds.respawn-use-limit", 3);
        sleepMat = straw(720);
        respawnMat = straw(724);
        useBed(first.player, sleepMat);
        require(first.player.isSleeping(), "native first nighttime click registers the mat and starts sleep");
        RegistrationInteractionChecks.bedEnter(first.player, respawnMat, ALLOWED).callEvent();
        sleepId = requireMat(sleepMat, first.player, new StrawBedUses(2, 3));
        first.player.wakeup(false);
        requireMat(sleepMat, first.player, new StrawBedUses(2, 3));
        respawnId = requireMat(respawnMat, first.player, new StrawBedUses(2, 3));
        protectedMat = sleepMat;
        require(!second.player.breakBlock(protectedMat.getRelative(BlockFace.WEST)) && deniedManualBreak,
                "a protection listener can still cancel an unauthorized manual break");
        requireMat(protectedMat, first.player, new StrawBedUses(2, 3));
        recordSleepUpdates();
        denySleepEntry = true;
        positionNearBed(first.player, protectedMat);
        require(!first.player.sleep(protectedMat.getLocation(), false) && !first.player.isSleeping()
                        && !denySleepEntry && sleepUpdates(sleepId).isEmpty(),
                "a cancelled native sleep entry spent no use");
        world.setGameRule(GameRule.PLAYERS_SLEEPING_PERCENTAGE, 100);
        sleep(first.player, unlimited);
        first.player.wakeup(false);
        require(unlimited.getType() == Material.STRAW_BED, "normal early wake preserves a registered mat");
    }

    private void startCancelledSkip() throws Exception {
        require(owned(first.player, unlimitedId).getBedCooldown() == cooldown, "early wake does not alter cooldown");
        cancelSkip = true;
        startNight(first.player, sleepMat);
    }

    private void checkCancelledSkip() throws Exception {
        require(nightSkips > 0 && first.player.isSleeping(), "native night skip was cancelled and the player stayed asleep");
        first.player.wakeup(false);
        unlist(first.player);
        cancelSkip = false;
        require(uses(sleepId).equals(new StrawBedUses(2, 3)), "cancelled skip and early wake spend nothing");
    }

    private void startShortenedSkip() throws Exception {
        shortenSkip = true;
        startNight(first.player, sleepMat);
    }

    private void checkShortenedSkip() throws Exception {
        unlist(first.player);
        shortenSkip = false;
        require(!first.player.isSleeping() && world.getTime() >= 15000,
                "Paper woke the sleeper after a zero-length skip that did not reach morning");
        require(uses(sleepId).equals(new StrawBedUses(2, 3)), "a zero-length skip spends no wear");
    }

    private void startFirstNight() throws Exception {
        var grant = plugin.getPlayerBedStore().grantRespawnPoint(first.player.getUniqueId(), second.player.getUniqueId(),
                unlimitedId, false);
        require(grant.point() != null, "staff grant shares a mat: " + grant.status());
        repeatLeaveEvent = true;
        startNight(first.player, sleepMat);
        startNight(second.player, unlimited);
    }

    private void checkFirstNight() throws Exception {
        require(!first.player.isSleeping() && !second.player.isSleeping() && world.getTime() < 1000,
                "Paper skipped the night and woke both sleepers");
        unlist(first.player);
        unlist(second.player);
        require(uses(sleepId).equals(new StrawBedUses(1, 3)), "completed sleep spends just one sleep use");
        require(!repeatLeaveEvent && sleepUpdates(sleepId).equals(List.of(new StrawBedUses(1, 3))),
                "duplicate leave notifications produced one persisted deduction");
        require(uses(unlimitedId).equals(new StrawBedUses(-1, -1)), "unlimited mat survives a completed sleep");
        require(owned(first.player, sleepId).getBedCooldown() == 0L && owned(first.player, unlimitedId).getBedCooldown() == cooldown,
                "successful sleep neither starts nor resets respawn cooldown");
    }

    private void checkSharingAndRespawnWear() throws Exception {
        plugin.getConfig().set("bed-sharing", true);
        var store = plugin.getPlayerBedStore();
        var invite = store.createShareInvite(first.player.getUniqueId(), first.player.getName(), second.player.getUniqueId(),
                second.player.getName(), sleepId, false, System.currentTimeMillis() + 10000);
        require(store.acceptShareInvite(invite, second.player.getUniqueId(), first.player.getName(), 1).point() == null,
                "share acceptance applies the separate Straw Bed quota");
        require(store.acceptShareInvite(invite, second.player.getUniqueId(), first.player.getName(), 2).point() != null,
                "sharing grants access to the same mat");
        completeRespawn(second.player, sleepId);
        require(uses(sleepId).equals(new StrawBedUses(1, 2)), "shared respawn spends only a physical respawn use");
        plugin.getConfig().set("exclusive-bed", true);
        require(store.grantRespawnPoint(first.player.getUniqueId(), second.player.getUniqueId(), respawnId, true).point() != null,
                "exclusive transfer preserves the original mat");
        plugin.getConfig().set("straw-beds.sleep-use-limit", -1);
        plugin.getConfig().set("straw-beds.respawn-use-limit", 2);
        store.renameOwnedPoint(first.player.getUniqueId(), sleepId, "Camp");
        store.close();
        store.reload();
        require(uses(sleepId).equals(new StrawBedUses(1, 2)) && uses(respawnId).equals(new StrawBedUses(2, 3)),
                "sharing, transfer, config changes and reopening storage leave the captured limits intact");
        remainingInvite = store.createShareInvite(second.player.getUniqueId(), second.player.getName(), UUID.randomUUID(),
                "StrawGuest", sleepId, true, System.currentTimeMillis() + 10000);
    }

    private void startFinalSleep() throws Exception {
        // Paper still completes sleep and wakes players with advance_time disabled. In that
        // case it does not attempt a clock skip or send the corresponding event.
        world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, false);
        skipsBeforePausedSleep = nightSkips;
        startNight(first.player, sleepMat);
        startNight(second.player, unlimited);
    }

    private void checkFinalSleep() throws Exception {
        unlist(first.player);
        unlist(second.player);
        require(!first.player.isSleeping() && world.getTime() == 15000 && nightSkips == skipsBeforePausedSleep,
                "Paper completed the final sleep with the clock paused and without dispatching a night skip");
        require(!second.player.isSleeping() && uses(unlimitedId).equals(new StrawBedUses(-1, -1)),
                "repeated normal sleep leaves the unlimited mat intact");
        require(sleepUpdates(sleepId).equals(List.of(new StrawBedUses(1, 3), new StrawBedUses(0, 2))),
                "the protected mat persisted its last sleep use once, leaving its respawn counter alone");
        requireMat(sleepMat, first.player, new StrawBedUses(0, 2));
        positionNearBed(first.player, sleepMat);
        require(!first.player.sleep(sleepMat.getLocation(), false), "a mat with zero sleep uses denies native sleep");
        completeRespawn(first.player, sleepId);
        requireMat(sleepMat, first.player, new StrawBedUses(0, 1));
        completeRespawn(first.player, sleepId);
        requireBroken(sleepMat, sleepId);
        requireNoStrawDrops(sleepMat);
        require(owned(first.player, sleepId) == null && owned(second.player, sleepId) == null
                        && plugin.getPlayerBedStore().getShareInvite(remainingInvite.inviteId()) == null,
                "the final respawn removed all owners and the pending transfer");
        world.setGameRule(GameRule.DO_DAYLIGHT_CYCLE, advancesTime);
    }

    private void checkRespawnExhaustion() throws Exception {
        plugin.getConfig().set("straw-beds.bed-cooldown", 0);
        completeRespawn(second.player, respawnId);
        completeRespawn(second.player, respawnId);
        require(uses(respawnId).equals(new StrawBedUses(2, 1)), "two respawns did not spend any sleep use");
        completeRespawn(second.player, respawnId);
        requireMat(respawnMat, second.player, new StrawBedUses(2, 0));
        startNight(second.player, respawnMat);
    }

    private void checkFirstSleepAfterRespawns() throws Exception {
        unlist(second.player);
        requireMat(respawnMat, second.player, new StrawBedUses(1, 0));
        startNight(second.player, respawnMat);
    }

    private void checkLastSleepAfterRespawns() throws Exception {
        unlist(second.player);
        requireBroken(respawnMat, respawnId);
        require(owned(second.player, respawnId) == null, "the final sleep removed transferred ownership");
    }

    private void checkReplacement() throws Exception {
        Block replacement = straw(720);
        Block foot = replacement.getRelative(BlockFace.WEST);
        new BlockMultiPlaceEvent(List.of(foot.getState(), replacement.getState()), foot.getRelative(BlockFace.DOWN),
                ItemStack.of(Material.STRAW_BED), first.player, true, EquipmentSlot.HAND).callEvent();
        RegistrationInteractionChecks.bedEnter(first.player, foot, ALLOWED).callEvent();
        replacementId = requireMat(replacement, first.player, new StrawBedUses(-1, 2));
        require(!sleepId.equals(replacementId), "replacement gets a fresh identity and the new starting limits");
        require(plugin.getStrawBeds().reserveRespawn(first.player, new BedData(replacement, first.player), sleepId) == null,
                "the old identity cannot reserve a replacement");
        requireMat(replacement, first.player, new StrawBedUses(-1, 2));
    }

    private void replaceDuringSleep() throws Exception {
        Block original = straw(728);
        plugin.getConfig().set("straw-beds.sleep-use-limit", 1);
        plugin.getConfig().set("straw-beds.respawn-use-limit", -1);
        RegistrationInteractionChecks.bedEnter(first.player, original, ALLOWED).callEvent();
        String oldId = requireMat(original, first.player, new StrawBedUses(1, -1));
        startNight(first.player, original);

        Block foot = original.getRelative(BlockFace.WEST);
        var before = List.of(original.getState(), foot.getState());
        straw(728);
        new BlockMultiPlaceEvent(before, foot.getRelative(BlockFace.DOWN), ItemStack.of(Material.STRAW_BED),
                second.player, true, EquipmentSlot.HAND).callEvent();
        RegistrationInteractionChecks.bedEnter(second.player, foot, ALLOWED).callEvent();
        require(!oldId.equals(requireMat(original, second.player, new StrawBedUses(1, -1))),
                "new placement while a player is asleep invalidates the old mat");
    }

    private void checkReplacementAfterWake() throws Exception {
        unlist(first.player);
        require(!first.player.isSleeping() && world.getTime() < 1000, "the player woke after the replacement");
        requireMat(world.getBlockAt(728, 100, 0), second.player, new StrawBedUses(1, -1));
    }

    private void startDawnSleep() throws Exception {
        Block mat = world.getBlockAt(728, 100, 0);
        dawnId = requireMat(mat, second.player, new StrawBedUses(1, -1));
        int night = 18000;
        int day = 24000;
        while (day - night > 1) {
            int tick = (night + day) / 2;
            setTime(tick);
            if (world.isDayTime()) {
                day = tick;
            } else {
                night = tick;
            }
        }
        setTime(night);
        // Leave this fixture out of the world's sleeper roster so the clock runs through
        // dawn normally and Player.tick wakes this participant individually.
        sleep(second.player, mat);
        sleepCounter.setInt(handle(second.player), 100);
    }

    private void tickDawnSleeper() throws Exception {
        require(world.isDayTime() && second.player.isDeeplySleeping(),
                "the world reached dawn while the sole fixture was still asleep");
        tickSleeper(second.player, 1);
        require(!second.player.isSleeping(), "Paper's individual tick woke the rested player at dawn");
    }

    static void tickSleeper(Player player, int ticks) throws Exception {
        Object nativePlayer = handle(player);
        Field valid = nativePlayer.getClass().getField("valid");
        boolean previous = valid.getBoolean(nativePlayer);
        var tick = nativePlayer.getClass().getMethod("doTick");
        try {
            valid.setBoolean(nativePlayer, true);
            for (int i = 0; i < ticks; i++) {
                tick.invoke(nativePlayer);
            }
        } finally {
            valid.setBoolean(nativePlayer, previous);
        }
    }

    private void checkDawnExhaustion() throws Exception {
        Block mat = world.getBlockAt(728, 100, 0);
        require(sleepUpdates(dawnId).equals(List.of(new StrawBedUses(0, -1))),
                "dawn persists the last sleep use with unlimited respawns");
        requireMat(mat, second.player, new StrawBedUses(0, -1));
        completeRespawn(second.player, dawnId);
        requireMat(mat, second.player, new StrawBedUses(0, -1));
        requireNoStrawDrops(mat);
    }

    private void startPersistenceSleep() throws Exception {
        plugin.getConfig().set("straw-beds.sleep-use-limit", 3);
        plugin.getConfig().set("straw-beds.respawn-use-limit", -1);
        Block mat = straw(732);
        RegistrationInteractionChecks.bedEnter(first.player, mat, ALLOWED).callEvent();
        requireMat(mat, first.player, new StrawBedUses(3, -1));
        startNight(first.player, mat);
    }

    private void checkPersistenceSleep() throws Exception {
        unlist(first.player);
        String id = requireMat(world.getBlockAt(732, 100, 0), first.player, new StrawBedUses(2, -1));
        require(sleepUpdates(id).equals(List.of(new StrawBedUses(2, -1))),
                "completed sleep persisted the three-to-two transition");
        java.nio.file.Files.writeString(probe.getDataPath().resolveSibling("straw-restart-id.txt"), id);
    }

    private void startOneUseNativeSleep() throws Exception {
        Block mat = startOneUseSleep(740);
        nativePlayers.add(handle(first.player));
        updateSleepStatus();
        require(mat.getType() == Material.STRAW_BED && sleepUpdates(oneUseId).isEmpty(),
                "a fresh one-use mat has not worn before Paper wakes the player");
    }

    private void checkOneUseNativeSleep() throws Exception {
        unlist(first.player);
        require(!first.player.isSleeping(), "Paper woke the player after the regular night skip");
        requireOneUseExhausted(740);
    }

    private void wakeAfterClockAdvance() throws Exception {
        startOneUseSleep(744);
        // A server integration may advance the clock and wake rested players in the
        // same tick, before Paper refreshes its cached sky brightness.
        world.setTime(0);
        first.player.wakeup(false);
        require(!first.player.isSleeping(), "the player woke normally after the clock moved to morning");
    }

    private void leaveAfterClockAdvanceAtNight() throws Exception {
        startOneUseSleep(744);
        world.setTime(18000);
        first.player.wakeup(false);
    }

    private void checkClockAdvanceAtNight() throws Exception {
        requireMat(world.getBlockAt(744, 100, 0), first.player, new StrawBedUses(1, 1));
        require(sleepUpdates(oneUseId).isEmpty(), "leaving after a clock change that leaves the world dark spends nothing");
    }

    private void checkOneUseClockAdvance() throws Exception {
        requireOneUseExhausted(744);
    }

    private Block startOneUseSleep(int x) throws Exception {
        plugin.getConfig().set("straw-beds.max-beds", 6);
        plugin.getConfig().set("straw-beds.sleep-use-limit", 1);
        plugin.getConfig().set("straw-beds.respawn-use-limit", 1);
        Block mat = world.getBlockAt(x, 100, 0);
        if (mat.getType() != Material.STRAW_BED) {
            mat = straw(x);
        }
        setNight();
        useBed(first.player, mat);
        require(first.player.isSleeping(), "normal native right click started sleep in a fresh mat");
        oneUseId = requireMat(mat, first.player, new StrawBedUses(1, 1));
        tickSleeper(first.player, 100);
        require(first.player.isDeeplySleeping(), "actual Paper player ticks reached deep sleep");
        return mat;
    }

    private void requireOneUseExhausted(int x) throws Exception {
        require(sleepUpdates(oneUseId).equals(List.of(new StrawBedUses(0, 1))),
                "the one-use Straw Bed recorded exactly one sleep use and retained its respawn use");
        requireMat(world.getBlockAt(x, 100, 0), first.player, new StrawBedUses(0, 1));
    }

    private void startJointSleep() throws Exception {
        plugin.getConfig().set("straw-beds.max-beds", 40);
        setMode("joint", 1);
        mixedMat = registerAt(748);
        mixedId = requireMat(mixedMat, first.player, joint(1));
        startNight(first.player, mixedMat);
    }

    private void checkJointSleep() throws Exception {
        unlist(first.player);
        require(!first.player.isSleeping(), "the final Joint sleep finished");
        requireBroken(mixedMat, mixedId);
    }

    private void startJointMixed() throws Exception {
        setMode("joint", 3);
        mixedMat = registerAt(752);
        mixedId = requireMat(mixedMat, first.player, joint(3));
        completeRespawn(first.player, mixedId);
        requireMat(mixedMat, first.player, joint(2));
        startNight(first.player, mixedMat);
    }

    private void checkJointMixed() throws Exception {
        unlist(first.player);
        requireMat(mixedMat, first.player, joint(1));
        completeRespawn(first.player, mixedId);
        requireBroken(mixedMat, mixedId);
    }

    private void startJointUnlimited() throws Exception {
        setMode("joint", -1);
        mixedMat = registerAt(756);
        mixedId = requireMat(mixedMat, first.player, joint(-1));
        completeRespawn(first.player, mixedId);
        startNight(first.player, mixedMat);
    }

    private void checkJointUnlimited() throws Exception {
        unlist(first.player);
        requireMat(mixedMat, first.player, joint(-1));
        // The first activation of Separate counts sleep and respawn performed in unlimited Joint.
        plugin.getConfig().set("straw-beds.sleep-use-limit", 2);
        plugin.getConfig().set("straw-beds.respawn-use-limit", 3);
        setMode("separate", -1);
        requireMat(mixedMat, first.player, new StrawBedUses(1, 2));
    }

    private void startProtectedJointSleep() throws Exception {
        setMode("joint", 1);
        protectedMat = registerAt(772);
        mixedId = requireMat(protectedMat, first.player, joint(1));
        vetoWearRemoval = true;
        startNight(first.player, protectedMat);
    }

    private void checkProtectedJointSleep() throws Exception {
        unlist(first.player);
        require(!vetoWearRemoval, "Paper's destruction event ran and the protection listener denied final removal");
        requireMat(protectedMat, first.player, joint(0));
        require(!first.player.isSleeping(), "the protected mat still allowed the player to finish waking");
        require(wearActor(plugin, mixedId) == null, "a veto on the foot cleared the saved wear marker");
    }

    private void checkReentrantWear() throws Exception {
        Block vetoed = registerWearMat(816);
        String vetoedId = BedsUtils.getRespawnPointUuid(vetoed);
        Block replacement = registerWearMat(820);
        String replacedId = BedsUtils.getRespawnPointUuid(replacement);
        changedMat = registerWearMat(824);
        changedId = BedsUtils.getRespawnPointUuid(changedMat);
        Listener changes = new Listener() {
            @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
            public void protectOrChange(BlockBreakEvent event) {
                if (!(event instanceof StrawBeds.WearBreakEvent)) {
                    return;
                }
                Block head = event.getBlock();
                if (head.equals(vetoed)) {
                    event.setCancelled(true);
                } else if (head.equals(replacement)) {
                    Block foot = head.getRelative(BlockFace.WEST);
                    var old = List.of(head.getState(), foot.getState());
                    RegistrationQuotaProbe.placeBed(world, head.getX(), Material.STRAW_BED);
                    new BlockMultiPlaceEvent(old, foot.getRelative(BlockFace.DOWN), ItemStack.of(Material.STRAW_BED),
                            first.player, true, EquipmentSlot.HAND).callEvent();
                } else if (head.equals(changedMat)) {
                    Block newFoot = head.getRelative(BlockFace.SOUTH);
                    newFoot.getRelative(BlockFace.DOWN).setType(Material.STONE, false);
                    head.getRelative(BlockFace.WEST).setType(Material.AIR, false);
                    Bed bed = (Bed) Material.STRAW_BED.createBlockData();
                    bed.setFacing(BlockFace.NORTH);
                    bed.setPart(Bed.Part.HEAD);
                    head.setBlockData(bed, false);
                    bed.setPart(Bed.Part.FOOT);
                    newFoot.setBlockData(bed, false);
                }
            }
        };
        Bukkit.getPluginManager().registerEvents(changes, probe);
        try {
            completeRespawn(first.player, vetoedId);
            requireMat(vetoed, first.player, joint(0));
            require(wearActor(plugin, vetoedId) == null, "a veto on the head cleared the saved wear marker");
            completeRespawn(first.player, replacedId);
            String newId = requireMat(replacement, first.player, joint(1));
            require(!replacedId.equals(newId) && uses(replacedId) == null,
                    "replacement during protection survived and the old binding was reconciled");
            completeRespawn(first.player, changedId);
            require(changedId.equals(BedsUtils.getRespawnPointUuid(changedMat))
                            && changedMat.getRelative(BlockFace.SOUTH).getType() == Material.STRAW_BED
                            && first.player.getUniqueId().equals(wearActor(plugin, changedId)),
                    "same-identity reshape left both new halves and the original actor pending");
        } finally {
            HandlerList.unregisterAll(changes);
        }
        plugin.getStrawBeds().onWearActorJoin(new PlayerJoinEvent(first.player, (Component) null));
    }

    private void checkReshapedRetry() throws Exception {
        require(changedMat.getType().isAir() && changedMat.getRelative(BlockFace.SOUTH).getType().isAir()
                        && uses(changedId) == null && wearActor(plugin, changedId) == null,
                "fresh protection approvals removed the reshaped mat and resolved its wear marker");
        requireNoStrawDrops(changedMat);
    }

    private void checkNativeDestruction() throws Exception {
        naturalMat = registerWearMat(828);
        naturalId = requireMat(naturalMat, first.player, joint(1));
        destroyNatively(naturalMat);
    }

    private void destroyNatively(Block mat) throws Exception {
        Class<?> pos = Class.forName("net.minecraft.core.BlockPos");
        Object location = pos.getConstructor(int.class, int.class, int.class)
                .newInstance(mat.getX(), mat.getY(), mat.getZ());
        require((boolean) level.getClass().getMethod("destroyBlock", pos, boolean.class,
                        Class.forName("net.minecraft.world.entity.Entity"), int.class)
                        .invoke(level, location, false, null, 512),
                "Paper genuinely destroyed a registered mat");
    }

    private void verifyNativeDestruction() throws Exception {
        requireBroken(naturalMat, naturalId);
        require(owned(first.player, naturalId) == null, "native destruction still reconciled the saved owner");
    }

    private void parkWearForNativeDestruction() throws Exception {
        var sharedActorMats = parkOfflineWear(840, 844);
        destroyedWear = sharedActorMats.getFirst();
        remainingWear = sharedActorMats.getLast();
        lastOfflineWear = parkOfflineWear(848).getFirst();
        Block head = destroyedWear.head();
        new BlockDestroyEvent(head, Material.AIR.createBlockData(), head.getBlockData(), 0, false).callEvent();
    }

    private List<ParkedWear> parkOfflineWear(int... locations) throws Exception {
        try (var actor = new InventoryDragChecks.PaperMenu(world)) {
            UUID actorId = actor.player.getUniqueId();
            var mats = new ArrayList<ParkedWear>();
            var reservations = new ArrayList<StrawBeds.Reservation>();
            for (int x : locations) {
                Block head = straw(x);
                PlayerUtils.registerRespawnPoint(actor.player, head, BedData.RespawnPointType.STRAW_BED);
                String id = requireMat(head, actor.player, joint(1));
                mats.add(new ParkedWear(head, id, actorId));
                var reservation = plugin.getStrawBeds().reserveRespawn(actor.player, owned(actor.player, id), id);
                require(reservation != null, "the original actor reserved the last use");
                reservations.add(reservation);
            }
            actor.disconnect();
            reservations.forEach(plugin.getStrawBeds()::completeRespawn);
            return mats;
        }
    }

    private void failNativeWearCleanup() throws Exception {
        require(destroyedWear.head().getType() == Material.STRAW_BED, "observing a destroy event left the mat in place");
        requireParked(destroyedWear);
        requireParked(remainingWear);
        requireParked(lastOfflineWear);
        try (var db = database(); var sql = db.createStatement()) {
            sql.executeUpdate("""
                    CREATE TRIGGER fail_parked_wear_notice BEFORE INSERT ON pending_messages
                    WHEN NEW.player_uuid = '%s'
                    BEGIN SELECT RAISE(ABORT, 'parked wear notice failed'); END
                    """.formatted(destroyedWear.actor()));
        }
        destroyNatively(destroyedWear.head());
        destroyNatively(lastOfflineWear.head());
    }

    private void retryNativeWearCleanup() throws Exception {
        var store = plugin.getPlayerBedStore();
        try (var db = database(); var sql = db.createStatement()) {
            try {
                require(destroyedWear.head().getType().isAir()
                                && store.readOwnedPoint(destroyedWear.actor(), destroyedWear.id()) != null
                                && store.readPendingMessages(destroyedWear.actor()).isEmpty(),
                        "the notice failure rolled back the binding and ownership removal after real destruction");
                requireParked(destroyedWear);
                requireParked(remainingWear);
                requireBroken(lastOfflineWear.head(), lastOfflineWear.id());
                require(!hasPendingWear(lastOfflineWear) && !isOfflineWearActor(lastOfflineWear.actor()),
                        "committing destruction of the last mat retired its absent actor without a join");
            } finally {
                sql.executeUpdate("DROP TRIGGER fail_parked_wear_notice");
            }
        }

        var destruction = new BedDestroyedListener(plugin);
        destruction.retryDestroyedPoints();
        requireBroken(destroyedWear.head(), destroyedWear.id());
        require(!hasPendingWear(destroyedWear)
                        && store.readOwnedPoint(destroyedWear.actor(), destroyedWear.id()) == null,
                "journal retry retired exactly the committed original binding");
        requireParked(remainingWear);
        var notices = store.readPendingMessages(destroyedWear.actor());
        require(notices.size() == 1, "successful retry queued one destruction notice");

        Block location = destroyedWear.head();
        Block foot = location.getRelative(BlockFace.WEST);
        var replaced = List.of(location.getState(), foot.getState());
        Block replacement = straw(location.getX());
        new BlockMultiPlaceEvent(replaced, foot.getRelative(BlockFace.DOWN), ItemStack.of(Material.STRAW_BED),
                second.player, true, EquipmentSlot.HAND).callEvent();
        String replacementId = requireMat(replacement, second.player, joint(1));
        require(!replacementId.equals(destroyedWear.id()), "the replacement has its own registered binding");

        store.recordDestroyedPoints(List.of(DestroyedPoint.at(replacement, false, destroyedWear.id())));
        destruction.retryDestroyedPoints();
        require(replacementId.equals(requireMat(replacement, second.player, joint(1)))
                        && store.readPendingMessages(destroyedWear.actor()).equals(notices),
                "replaying the original binding preserved the replacement and queued no duplicate notice");
        plugin.getStrawBeds().onWearActorJoin(new PlayerJoinEvent(second.player, (Component) null));
    }

    private void returnOriginalWearActor() throws Exception {
        requireParked(remainingWear);
        require(remainingWear.head().getType() == Material.STRAW_BED,
                "another player's return left the original actor's mat waiting");
        returningWearActor = new InventoryDragChecks.PaperMenu(world, remainingWear.actor());
        plugin.getStrawBeds().onWearActorJoin(new PlayerJoinEvent(returningWearActor.player, (Component) null));
    }

    private void verifyReturnedWear() throws Exception {
        Block head = remainingWear.head();
        var halves = List.of(head, head.getRelative(BlockFace.WEST));
        requireBroken(head, remainingWear.id());
        require(returnedWearBreaks.equals(halves) && returnedWearDestructions.equals(halves),
                "the original actor received one approval per half through both protection events");
        require(!hasPendingWear(remainingWear) && !isOfflineWearActor(remainingWear.actor()),
                "no parked state remained after the original actor's final mat was removed");
        requireNoStrawDrops(head);
    }

    @EventHandler
    public void observeReturnedWearBreak(BlockBreakEvent event) {
        if (returningWearActor != null && event instanceof StrawBeds.WearBreakEvent
                && event.getPlayer() == returningWearActor.player) {
            returnedWearBreaks.add(event.getBlock());
        }
    }

    @EventHandler
    public void observeReturnedWearDestruction(BlockDestroyEvent event) {
        if (returningWearActor != null && event instanceof StrawBeds.WearDestroyEvent) {
            var head = remainingWear.head();
            if (event.getBlock().equals(head) || event.getBlock().equals(head.getRelative(BlockFace.WEST))) {
                returnedWearDestructions.add(event.getBlock());
            }
        }
    }

    private void requireParked(ParkedWear mat) throws Exception {
        require(hasPendingWear(mat) && isOfflineWearActor(mat.actor())
                        && mat.actor().equals(wearActor(plugin, mat.id())) && joint(0).equals(uses(mat.id())),
                "the absent actor still owns pending wear for " + mat.id());
    }

    private boolean hasPendingWear(ParkedWear mat) throws Exception {
        Field field = StrawBeds.class.getDeclaredField("exhausted");
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(plugin.getStrawBeds())).containsKey(mat.id());
    }

    private boolean isOfflineWearActor(UUID actor) throws Exception {
        Field field = StrawBeds.class.getDeclaredField("offlineWearActors");
        field.setAccessible(true);
        return ((Set<?>) field.get(plugin.getStrawBeds())).contains(actor);
    }

    private record ParkedWear(Block head, String id, UUID actor) {
    }

    private Block registerWearMat(int x) {
        Block mat = straw(x);
        PlayerUtils.registerRespawnPoint(first.player, mat, BedData.RespawnPointType.STRAW_BED);
        return mat;
    }

    static void stageRestartWear(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> complete)
            throws Exception {
        // Stage after the menu probe, whose deliberate mode changes would retire this pending wear.
        plugin.getConfig().set("straw-beds.enabled", true);
        plugin.getConfig().set("straw-beds.usage-mode", "separate");
        plugin.getConfig().set("straw-beds.sleep-use-limit", 1);
        plugin.getConfig().set("straw-beds.respawn-use-limit", 1);
        plugin.getPlayerBedStore().applyStrawBedMode(plugin.getConfig());
        plugin.getStrawBeds().reloadCleanup();
        world.addPluginChunkTicket(51, 0, probe);
        world.addPluginChunkTicket(52, 0, probe);
        world.getBlockAt(831, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(832, 99, 0).setType(Material.STONE, false);
        Block restartMat = RegistrationQuotaProbe.placeBed(world, 832, Material.STRAW_BED);
        String restartMatId;
        UUID restartActor;
        try (var actor = new InventoryDragChecks.PaperMenu(world)) {
            restartActor = actor.player.getUniqueId();
            PlayerUtils.registerRespawnPoint(actor.player, restartMat, BedData.RespawnPointType.STRAW_BED);
            restartMatId = BedsUtils.getRespawnPointUuid(restartMat);
            require(restartMatId != null, "registered a Straw Bed for offline restart wear");
            var point = plugin.getPlayerBedStore().readOwnedPoint(restartActor, restartMatId);
            var reservation = plugin.getStrawBeds().reserveRespawn(actor.player, point, restartMatId);
            require(reservation != null, "reserved the Separate respawn use");
            plugin.getStrawBeds().completeRespawn(reservation);
            world.setTime(15000);
            Object level = world.getClass().getMethod("getHandle").invoke(world);
            level.getClass().getMethod("updateSkyBrightness").invoke(level);
            sleep(actor.player, restartMat);
            tickSleeper(actor.player, 100);
            world.setTime(0);
            actor.player.wakeup(false);
            new PlayerQuitEvent(actor.player, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED).callEvent();
            actor.disconnect();
        }
        Bukkit.getScheduler().runTaskLater(probe, () -> {
            try {
                require(new StrawBedUses(0, 0).equals(plugin.getPlayerBedStore().readStrawBedUses(restartMatId))
                                && restartActor.equals(wearActor(plugin, restartMatId))
                                && restartMat.getType() == Material.STRAW_BED,
                        "the disconnected actor's completed sleep left an exhausted mat and durable wear");
                Files.write(probe.getDataPath().resolveSibling("straw-restart-wear.txt"),
                        List.of(restartMatId, restartActor.toString()));
            } catch (Exception | AssertionError | LinkageError failure) {
                complete.accept(failure);
                return;
            }
            complete.accept(null);
        }, 3L);
    }

    private static UUID wearActor(RustBeds plugin, String id) throws SQLException {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + plugin.getDataPath().resolve("respawn-points.db"));
             var statement = db.prepareStatement("SELECT wear_cleanup_player FROM bed_blocks WHERE bed_uuid = ?")) {
            statement.setString(1, id);
            try (var rows = statement.executeQuery()) {
                String actor = rows.next() ? rows.getString(1) : null;
                return actor == null ? null : UUID.fromString(actor);
            }
        }
    }

    private void checkModeSwitches() throws Exception {
        setMode("separate", -1);
        Block prior = world.getBlockAt(732, 100, 0);
        String id = requireMat(prior, first.player, new StrawBedUses(2, -1));
        requireMat(world.getBlockAt(740, 100, 0), first.player, new StrawBedUses(0, 1));
        Block legacy = straw(776);
        PlayerUtils.registerRespawnPoint(first.player, legacy, BedData.RespawnPointType.STRAW_BED);
        legacyId = BedsUtils.getRespawnPointUuid(legacy);
        Block legacyZero = straw(780);
        PlayerUtils.registerRespawnPoint(first.player, legacyZero, BedData.RespawnPointType.STRAW_BED);
        legacyZeroId = BedsUtils.getRespawnPointUuid(legacyZero);
        simulateLegacy(legacyId, 2, 5);
        simulateLegacy(legacyZeroId, 0, -1);
        reloadMode("joint", 4);
        // The first switch above captured this mat's Joint mode with a limit of one.
        requireMat(prior, first.player, joint(0));
        requireMat(legacy, first.player, joint(2));
        requireMat(legacyZero, first.player, joint(0));
        completeRespawn(first.player, legacyId);
        requireMat(legacy, first.player, joint(1));
        reloadMode("separate", 4);
        requireMat(prior, first.player, new StrawBedUses(2, -1));
        requireMat(legacy, first.player, new StrawBedUses(2, 4));
        requireMat(legacyZero, first.player, new StrawBedUses(0, -1));
        reloadMode("joint", 4);
        requireMat(legacy, first.player, joint(1));
        reloadMode("separate", 4);
        requireMat(legacy, first.player, new StrawBedUses(2, 4));
        java.nio.file.Files.write(probe.getDataPath().resolveSibling("straw-restart-id.txt"),
                List.of(id, legacyId, legacyZeroId));
    }

    private Block registerAt(int x) {
        Block mat = straw(x);
        RegistrationInteractionChecks.bedEnter(first.player, mat, ALLOWED).callEvent();
        return mat;
    }

    private void setMode(String mode, int jointLimit) throws Exception {
        plugin.getConfig().set("straw-beds.usage-mode", mode);
        plugin.getConfig().set("straw-beds.joint-use-limit", jointLimit);
        plugin.getPlayerBedStore().applyStrawBedMode(plugin.getConfig());
        plugin.getStrawBeds().reloadCleanup();
    }

    private void reloadMode(String mode, int jointLimit) throws Exception {
        var config = plugin.getConfig();
        config.set("straw-beds.usage-mode", mode);
        config.set("straw-beds.joint-use-limit", jointLimit);
        var file = plugin.getDataPath().resolve("config.yml");
        String previous = java.nio.file.Files.readString(file);
        try {
            config.save(file.toFile());
            plugin.reloadPluginSettings();
        } finally {
            java.nio.file.Files.writeString(file, previous);
        }
    }

    private void simulateLegacy(String id, int sleep, int respawn) throws SQLException {
        try (var db = database(); var statement = db.prepareStatement("""
                UPDATE bed_blocks SET sleep_count = NULL, respawn_count = NULL, joint_uses = NULL,
                    sleep_uses = ?, respawn_uses = ? WHERE bed_uuid = ?
                """)) {
            statement.setInt(1, sleep);
            statement.setInt(2, respawn);
            statement.setString(3, id);
            require(statement.executeUpdate() == 1, "created an old-format balance row");
        }
    }

    private static StrawBedUses joint(int remaining) {
        return new StrawBedUses(remaining, remaining, StrawBedMode.JOINT);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void denySelectedSleep(PlayerBedEnterEvent event) {
        if (denySleepEntry && event.getPlayer() == first.player && event.getBed().equals(protectedMat)) {
            denySleepEntry = false;
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void denyProtectedBreak(BlockBreakEvent event) {
        if (protectedMat != null && event.getPlayer() == second.player
                && event.getBlock().equals(protectedMat.getRelative(BlockFace.WEST))) {
            deniedManualBreak = true;
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void denyProtectedPhysics(BlockPhysicsEvent event) {
        if (protectedMat != null && event.getBlock().equals(protectedMat) && event.getChangedType().isAir()) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void denyProtectedNaturalBreak(BlockDestroyEvent event) {
        if (vetoWearRemoval && event.getBlock().equals(protectedMat.getRelative(BlockFace.WEST))) {
            vetoWearRemoval = false;
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void repeatSleepLeave(PlayerBedLeaveEvent event) {
        if (repeatLeaveEvent && event.getBed().equals(sleepMat)) {
            repeatLeaveEvent = false;
            new PlayerBedLeaveEvent(event.getPlayer(), event.getBed(), false).callEvent();
        }
    }

    private void recordSleepUpdates() throws SQLException {
        try (var db = database(); var statement = db.createStatement()) {
            statement.executeUpdate("CREATE TABLE probe_sleep_updates (bed_uuid TEXT, sleep INTEGER, respawn INTEGER)");
            statement.executeUpdate("""
                    CREATE TRIGGER probe_sleep_updates_after_write AFTER UPDATE OF sleep_count ON bed_blocks
                    WHEN NEW.sleep_count > OLD.sleep_count AND NEW.sleep_uses IS NOT NULL
                    BEGIN
                        INSERT INTO probe_sleep_updates VALUES (NEW.bed_uuid,
                            CASE WHEN NEW.sleep_uses = -1 THEN -1 ELSE max(0, NEW.sleep_uses - NEW.sleep_count) END,
                            CASE WHEN NEW.respawn_uses = -1 THEN -1 ELSE max(0, NEW.respawn_uses - NEW.respawn_count) END);
                    END
                    """);
        }
    }

    private List<StrawBedUses> sleepUpdates(String id) throws SQLException {
        try (var db = database(); var statement = db.prepareStatement(
                "SELECT sleep, respawn FROM probe_sleep_updates WHERE bed_uuid = ? ORDER BY rowid")) {
            statement.setString(1, id);
            try (var rows = statement.executeQuery()) {
                List<StrawBedUses> updates = new ArrayList<>();
                while (rows.next()) {
                    updates.add(new StrawBedUses(rows.getInt(1), rows.getInt(2)));
                }
                return updates;
            }
        }
    }

    private Connection database() throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + plugin.getDataPath().resolve("respawn-points.db"));
    }

    private void requireNoStrawDrops(Block head) {
        require(world.getNearbyEntitiesByType(Item.class, head.getLocation().add(0.5, 0.5, 0.5), 2.0).stream()
                        .noneMatch(item -> item.getItemStack().getType() == Material.STRAW_BED),
                "usage exhaustion did not create a Straw Bed item drop");
    }

    static void verifyRestart(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> complete)
            throws Exception {
        var saved = Files.readAllLines(probe.getDataPath().resolveSibling("straw-restart-wear.txt"));
        String matId = saved.getFirst();
        UUID actorId = UUID.fromString(saved.get(1));
        Block mat = world.getBlockAt(832, 100, 0);
        mat.getChunk().addPluginChunkTicket(probe);
        try (var other = new InventoryDragChecks.PaperMenu(world)) {
            plugin.getStrawBeds().onWearActorJoin(new PlayerJoinEvent(other.player, (Component) null));
        }
        Bukkit.getScheduler().runTaskLater(probe, () -> {
            try {
                require(mat.getType() == Material.STRAW_BED && actorId.equals(wearActor(plugin, matId))
                                && new StrawBedUses(0, 0).equals(plugin.getPlayerBedStore().readStrawBedUses(matId)),
                        "pending wear survived restart and an unrelated return while the original actor stayed offline");
                var actor = new InventoryDragChecks.PaperMenu(world, actorId);
                var approved = new ArrayList<Block>();
                Listener protection = new Listener() {
                    @EventHandler
                    public void observeWear(BlockBreakEvent event) {
                        if (event instanceof StrawBeds.WearBreakEvent && event.getPlayer() == actor.player) {
                            approved.add(event.getBlock());
                        }
                    }
                };
                Bukkit.getPluginManager().registerEvents(protection, probe);
                plugin.getStrawBeds().onWearActorJoin(new PlayerJoinEvent(actor.player, (Component) null));
                Bukkit.getScheduler().runTaskLater(probe, () -> {
                    try (actor) {
                        Block foot = mat.getRelative(BlockFace.WEST);
                        require(approved.equals(List.of(mat, foot)) && mat.getType().isAir() && foot.getType().isAir()
                                        && wearActor(plugin, matId) == null
                                        && plugin.getPlayerBedStore().readStrawBedUses(matId) == null,
                                "returning original actor received both approvals and resolved wear exactly once");
                        verifyRestartModes(probe, plugin, world);
                    } catch (Exception | AssertionError | LinkageError failure) {
                        complete.accept(failure);
                        return;
                    } finally {
                        HandlerList.unregisterAll(protection);
                    }
                    complete.accept(null);
                }, 3L);
            } catch (Exception | AssertionError | LinkageError failure) {
                complete.accept(failure);
            }
        }, 25L);
    }

    private static void verifyRestartModes(JavaPlugin probe, RustBeds plugin, World world) throws Exception {
        Block head = world.getBlockAt(732, 100, 0);
        var ids = java.nio.file.Files.readAllLines(probe.getDataPath().resolveSibling("straw-restart-id.txt"));
        String expected = ids.getFirst();
        var store = plugin.getPlayerBedStore();
        var candidate = new org.bukkit.configuration.file.YamlConfiguration();
        var configFile = plugin.getDataPath().resolve("config.yml").toFile();
        candidate.load(configFile);
        candidate.set("straw-beds.usage-mode", "joint");
        candidate.save(configFile);
        plugin.reloadPluginSettings();
        require(joint(0).equals(store.readStrawBedUses(expected)) && joint(1).equals(store.readStrawBedUses(ids.get(1)))
                        && joint(0).equals(store.readStrawBedUses(ids.get(2))),
                "Joint after restart used the prior action counts and the legacy caps");
        candidate.set("straw-beds.usage-mode", "separate");
        candidate.save(configFile);
        plugin.reloadPluginSettings();
        require(head.getType() == Material.STRAW_BED && expected.equals(BedsUtils.getRespawnPointUuid(head))
                        && expected.equals(BedsUtils.getRespawnPointUuid(head.getRelative(BlockFace.WEST)))
                        && new StrawBedUses(2, -1).equals(plugin.getPlayerBedStore().readStrawBedUses(expected)),
                "World and SQLite restart preserve the mat ID, both halves and captured counters");
        require(new StrawBedUses(2, 4).equals(plugin.getPlayerBedStore().readStrawBedUses(ids.get(1)))
                        && new StrawBedUses(0, -1).equals(plugin.getPlayerBedStore().readStrawBedUses(ids.get(2)))
                        && world.getBlockAt(776, 100, 0).getType() == Material.STRAW_BED
                        && world.getBlockAt(780, 100, 0).getType() == Material.STRAW_BED,
                "restart preserved the migrated legacy cap, post-migration wear and both physical mats");
        var level = world.getClass().getMethod("getHandle").invoke(world);
        world.setTime(15000);
        level.getClass().getMethod("updateSkyBrightness").invoke(level);
        try (var client = new InventoryDragChecks.PaperMenu(world)) {
            sleep(client.player, head);
            client.player.wakeup(false);
            require(head.getType() == Material.STRAW_BED
                            && new StrawBedUses(2, -1).equals(plugin.getPlayerBedStore().readStrawBedUses(expected)),
                    "wake protection is reinstalled for a saved mat on startup and early wake preserves its counters");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSkip(ClockTimeSkipEvent event) {
        if (event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) {
            nightSkips++;
            event.setCancelled(cancelSkip);
            if (shortenSkip) {
                event.setSkipAmount(0);
            }
        }
    }

    private void startNight(Player player, Block mat) throws Exception {
        setNight();
        sleep(player, mat);
        Object nativePlayer = handle(player);
        sleepCounter.setInt(nativePlayer, 100);
        nativePlayers.add(nativePlayer);
        updateSleepStatus();
    }

    private void setNight() throws Exception {
        setTime(15000);
    }

    private void setTime(long time) throws Exception {
        world.setTime(time);
        level.getClass().getMethod("updateSkyBrightness").invoke(level);
    }

    private void unlist(Player player) throws Exception {
        nativePlayers.remove(handle(player));
        updateSleepStatus();
    }

    private void updateSleepStatus() throws Exception {
        level.getClass().getMethod("updateSleepingPlayerList").invoke(level);
    }

    private static Object handle(Player player) throws Exception {
        return player.getClass().getMethod("getHandle").invoke(player);
    }

    static void sleep(Player player, Block block) throws Exception {
        require(trySleep(player, block) && player.isSleeping(), "Paper accepted normal Straw Bed sleep");
    }

    static boolean trySleep(Player player, Block block) throws Exception {
        positionNearBed(player, block);
        return player.sleep(block.getLocation(), false);
    }

    private void useBed(Player player, Block block) throws Exception {
        Object handle = positionNearBed(player, block);
        Class<?> pos = Class.forName("net.minecraft.core.BlockPos");
        Object coordinates = pos.getConstructor(int.class, int.class, int.class)
                .newInstance(block.getX(), block.getY(), block.getZ());
        Object state = level.getClass().getMethod("getBlockState", pos).invoke(level, coordinates);
        Object nativeBlock = state.getClass().getMethod("getBlock").invoke(state);
        var use = Class.forName("net.minecraft.world.level.block.AbstractBedBlock").getDeclaredMethod("useWithoutItem",
                state.getClass(), Class.forName("net.minecraft.world.level.Level"), pos,
                Class.forName("net.minecraft.world.entity.player.Player"), Class.forName("net.minecraft.world.phys.BlockHitResult"));
        use.setAccessible(true);
        use.invoke(nativeBlock, state, level, coordinates, handle, null);
    }

    private Block deployMat(Player player) throws Exception {
        return deployMat(player, world, level);
    }

    static Block deployMat(Player player, World world, Object level) throws Exception {
        int x = 708;
        int z = 8;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                world.getBlockAt(x + dx, 99, z + dz).setType(Material.STONE, false);
            }
        }
        player.getInventory().setItemInMainHand(ItemStack.of(Material.STRAW_BED));
        Block clicked = world.getBlockAt(x, 100, z);
        Object handle = positionNearBed(player, clicked);
        Class<?> pos = Class.forName("net.minecraft.core.BlockPos");
        Object support = pos.getConstructor(int.class, int.class, int.class).newInstance(x, 99, z);
        Class<?> vector = Class.forName("net.minecraft.world.phys.Vec3");
        Object hitPosition = vector.getConstructor(double.class, double.class, double.class)
                .newInstance(x + 0.5, 100.0, z + 0.5);
        Class<?> direction = Class.forName("net.minecraft.core.Direction");
        Class<?> hitType = Class.forName("net.minecraft.world.phys.BlockHitResult");
        Object hit = hitType.getConstructor(vector, direction, pos, boolean.class)
                .newInstance(hitPosition, direction.getField("UP").get(null), support, false);
        Object gameMode = handle.getClass().getField("gameMode").get(handle);
        Object stack = handle.getClass().getMethod("getMainHandItem").invoke(handle);
        Class<?> hand = Class.forName("net.minecraft.world.InteractionHand");
        gameMode.getClass().getMethod("useItemOn", handle.getClass(), Class.forName("net.minecraft.world.level.Level"),
                stack.getClass(), hand, hitType).invoke(gameMode, handle, level, stack, hand.getField("MAIN_HAND").get(null), hit);
        player.getInventory().setItemInMainHand(null);
        require(clicked.getType() == Material.STRAW_BED, "Paper placed a native Straw Bed item");
        return clicked;
    }

    private static Object positionNearBed(Player player, Block block) throws Exception {
        Object handle = handle(player);
        handle.getClass().getMethod("setPos", double.class, double.class, double.class)
                .invoke(handle, block.getX() + 0.5, (double) block.getY(), block.getZ() + 1.5);
        return handle;
    }

    private Block straw(int x) {
        world.addPluginChunkTicket(x >> 4, 0, probe);
        world.addPluginChunkTicket((x - 1) >> 4, 0, probe);
        world.getBlockAt(x, 99, 0).setType(Material.STONE, false);
        world.getBlockAt(x - 1, 99, 0).setType(Material.STONE, false);
        return RegistrationQuotaProbe.placeBed(world, x, Material.STRAW_BED);
    }

    private String requireMat(Block head, Player player, StrawBedUses expected) throws Exception {
        String uuid = BedsUtils.getRespawnPointUuid(head);
        require(uuid != null && uuid.equals(BedsUtils.getRespawnPointUuid(head.getRelative(BlockFace.WEST)))
                && owned(player, uuid).isStrawBed() && uses(uuid).equals(expected), "both halves share the saved mat and uses");
        return uuid;
    }

    private void requireBroken(Block head, String uuid) throws Exception {
        require(head.getType().isAir() && head.getRelative(BlockFace.WEST).getType().isAir() && uses(uuid) == null,
                "wear removed both halves and the original physical binding (head=" + head.getType()
                        + ", foot=" + head.getRelative(BlockFace.WEST).getType() + ", remaining=" + uses(uuid) + ")");
    }

    private BedData owned(Player player, String uuid) throws Exception {
        return plugin.getPlayerBedStore().readOwnedPoint(player.getUniqueId(), uuid);
    }

    private StrawBedUses uses(String uuid) throws Exception {
        return plugin.getPlayerBedStore().readStrawBedUses(uuid);
    }

    private void completeRespawn(Player player, String uuid) throws Exception {
        var reservation = plugin.getStrawBeds().reserveRespawn(player, owned(player, uuid), uuid);
        require(reservation != null, "respawn fixture reserved an available Straw Bed use");
        plugin.getStrawBeds().completeRespawn(reservation);
    }

    private interface Step {
        void run() throws Exception;
    }
}
