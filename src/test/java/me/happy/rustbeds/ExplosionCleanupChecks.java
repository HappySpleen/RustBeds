package me.happy.rustbeds;

import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PlayerBedStore;
import org.bukkit.Bukkit;
import org.bukkit.ExplosionResult;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Marker;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class ExplosionCleanupChecks implements Listener {
    private final RustBeds plugin;
    private final World world;
    private final PlayerBedStore store;
    private Point cancelledBed;
    private Point sparedAnchor;
    private Point anchorOrigin;
    private Point collateralBed;
    private boolean sawBedOrigin;
    private boolean sawAnchorOrigin;

    private ExplosionCleanupChecks(RustBeds plugin, World world) {
        this.plugin = plugin;
        this.world = world;
        this.store = plugin.getPlayerBedStore();
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) throws Exception {
        var checks = new ExplosionCleanupChecks(plugin, world);
        Bukkit.getPluginManager().registerEvents(checks, probe);
        checks.checkProtectedBreakAndBurn();
        checks.explodeRealOrigins();
        Point footOrigin = checks.explodeFromFootSnapshot();
        List<Point> entityCollateral = checks.explodeEntityCollateral();
        Point replacedBeforeConfirmation = checks.replaceBeforeExplosionConfirmation();
        Bukkit.getScheduler().runTaskLater(probe, () -> {
            try {
                checks.assertRemoved(checks.cancelledBed);
                checks.assertRemoved(checks.anchorOrigin);
                checks.assertFailedCollateralCleanup();
                checks.assertRemoved(footOrigin);
                for (Point point : entityCollateral) {
                    checks.assertRemoved(point);
                }
                checks.assertPreserved(checks.sparedAnchor);
                checks.assertRemoved(replacedBeforeConfirmation);
                Point replacement = checks.register(false, replacedBeforeConfirmation.block().getX(), 1);
                checks.assertPreserved(replacement);
                checks.execute("DROP TRIGGER fail_explosion_cleanup");
            } catch (Exception | AssertionError | LinkageError failure) {
                finish.accept(failure);
                return;
            } finally {
                HandlerList.unregisterAll(checks);
            }
            Bukkit.getScheduler().runTaskLater(probe, () -> {
                try {
                    checks.assertRemoved(checks.collateralBed);
                    checks.checkReplacement(false, 288);
                    checks.checkReplacement(true, 292);
                    probe.getLogger().info("EXPLOSION_CLEANUP_PROBE_PASSED");
                    finish.accept(null);
                } catch (Exception | AssertionError | LinkageError failure) {
                    finish.accept(failure);
                }
            }, 21L);
        }, 2L);
    }

    private void explodeRealOrigins() throws Exception {
        cancelledBed = register(false, 192, 2);
        sparedAnchor = register(true, 196, 1);
        anchorOrigin = register(true, 224, 1);
        collateralBed = register(false, 226, 1);
        execute("CREATE TRIGGER fail_explosion_cleanup BEFORE DELETE ON bed_blocks WHEN OLD.bed_uuid = '"
                + collateralBed.uuid() + "' BEGIN SELECT RAISE(ABORT, 'injected explosion cleanup failure'); END");
        explodeOrigin(cancelledBed);
        explodeOrigin(anchorOrigin);
        require(sawBedOrigin && sawAnchorOrigin, "Paper captured both original block states after removal");
        require(cancelledBed.block().getType().isAir() && sparedAnchor.block().getType() == Material.RESPAWN_ANCHOR,
                "cancelling collateral preserves the nearby anchor while the originating bed is gone");
        require(anchorOrigin.block().getType().isAir() && collateralBed.block().getType().isAir(),
                "the permitted anchor explosion destroys the origin and collateral bed");
        require(store.readPendingMessages(cancelledBed.owners().getFirst()).isEmpty(),
                "cleanup waits until the explosion event has finished");
    }

    private void checkProtectedBreakAndBurn() throws Exception {
        Point bed = register(false, 184, 1);
        Point anchor = register(true, 188, 1);
        var breakFoot = new BlockBreakEvent(bed.foot(), placementActor());
        breakFoot.setCancelled(true);
        breakFoot.callEvent();
        var burnAnchor = new BlockBurnEvent(anchor.block(), anchor.block().getRelative(BlockFace.UP));
        burnAnchor.setCancelled(true);
        burnAnchor.callEvent();
        assertPreserved(bed);
        assertPreserved(anchor);

        new BlockBreakEvent(bed.foot(), placementActor()).callEvent();
        bed.foot().setType(Material.AIR, false);
        new BlockBurnEvent(anchor.block(), anchor.block().getRelative(BlockFace.UP)).callEvent();
        anchor.block().setType(Material.AIR, false);
        assertRemoved(bed);
        assertRemoved(anchor);
    }

    private void assertFailedCollateralCleanup() throws Exception {
        UUID owner = collateralBed.owners().getFirst();
        require(store.readOwnedPoint(owner, collateralBed.uuid()) != null
                && store.getShareInvite(collateralBed.inviteId()) != null
                && store.readPendingMessages(owner).isEmpty(), "failed explosion cleanup rolls back all writes");
        try {
            BedsUtils.readRespawnPointUuid(collateralBed.block(), false);
            throw new AssertionError("the stuck collateral UUID remained usable");
        } catch (SQLException expected) {
            require(expected.getMessage().contains("awaiting destruction"), "the old collateral UUID is held for retry");
        }
    }

    private Point replaceBeforeExplosionConfirmation() throws Exception {
        Point point = register(false, 296, 1);
        Marker marker = world.spawn(point.block().getLocation().add(0, 2, 0), Marker.class);
        execute("ALTER TABLE bed_blocks RENAME TO unavailable_bed_blocks");
        try {
            var blocks = new ArrayList<>(List.of(point.block(), point.foot()));
            new EntityExplodeEvent(marker, marker.getLocation(), blocks, 0F, ExplosionResult.DESTROY).callEvent();
            point.block().setType(Material.AIR, false);
            point.foot().setType(Material.AIR, false);
        } finally {
            execute("ALTER TABLE unavailable_bed_blocks RENAME TO bed_blocks");
            marker.remove();
        }
        BlockState replaced = point.foot().getState();
        Bed blue = (Bed) Bukkit.createBlockData(Material.BLUE_BED);
        blue.setFacing(BlockFace.EAST);
        blue.setPart(Bed.Part.HEAD);
        point.block().setBlockData(blue, false);
        blue.setPart(Bed.Part.FOOT);
        point.foot().setBlockData(blue, false);
        placementEvent(point.foot(), replaced, true).callEvent();
        try {
            BedsUtils.readRespawnPointUuid(point.block(), false);
            throw new AssertionError("an unresolved explosion allowed binding before confirmation");
        } catch (SQLException expected) {
            require(expected.getMessage().contains("awaiting destruction"), "next-tick confirmation guards the position");
        }
        return point;
    }

    private void execute(String sql) throws SQLException {
        var database = plugin.getDataFolder().toPath().resolve("respawn-points.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var statement = db.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void controlCollateral(BlockExplodeEvent event) {
        if (event.getBlock().equals(cancelledBed.block())) {
            sawBedOrigin = event.getExplodedBlockState().getType() == Material.RED_BED
                    && event.getBlock().getType().isAir();
            event.blockList().add(sparedAnchor.block());
            event.setCancelled(true);
        } else if (event.getBlock().equals(anchorOrigin.block())) {
            sawAnchorOrigin = event.getExplodedBlockState().getType() == Material.RESPAWN_ANCHOR
                    && event.getBlock().getType().isAir();
            event.blockList().clear();
            event.blockList().addAll(List.of(collateralBed.block(), collateralBed.foot()));
        }
    }

    private Point explodeFromFootSnapshot() throws Exception {
        Point point = register(false, 256, 1);
        Block foot = point.foot();
        BlockState snapshot = foot.getState();
        foot.setType(Material.AIR, false);
        new BlockExplodeEvent(foot, snapshot, new ArrayList<>(List.of(point.block())), 0F, ExplosionResult.DESTROY)
                .callEvent();

        BlockState intact = sparedAnchor.block().getState();
        var restored = new BlockExplodeEvent(sparedAnchor.block(), intact, new ArrayList<>(), 0F, ExplosionResult.DESTROY);
        restored.setCancelled(true);
        restored.callEvent();
        return point;
    }

    private List<Point> explodeEntityCollateral() throws Exception {
        Point anchor = register(true, 264, 1);
        Point bed = register(false, 268, 1);
        Marker marker = world.spawn(anchor.block().getLocation().add(0, 2, 0), Marker.class);
        try {
            var blocks = new ArrayList<>(List.of(anchor.block(), sparedAnchor.block(), bed.block(), bed.foot()));
            new EntityExplodeEvent(marker, marker.getLocation(), blocks, 0F, ExplosionResult.DESTROY).callEvent();
            anchor.block().setType(Material.AIR, false);
            bed.foot().setType(Material.AIR, false);
        } finally {
            marker.remove();
        }
        return List.of(anchor, bed);
    }

    private void checkReplacement(boolean anchor, int x) throws Exception {
        Point original = register(anchor, x, 1);
        Block placed = anchor ? original.block() : original.foot();
        placed.setType(Material.AIR, false);
        if (!anchor) {
            original.block().setType(Material.AIR, false);
        }
        BlockState replaced = placed.getState();
        place(anchor, x);
        placementEvent(placed, replaced, false).callEvent();
        assertPreserved(original);
        var cancelled = placementEvent(placed, replaced, true);
        cancelled.setCancelled(true);
        cancelled.callEvent();
        assertPreserved(original);

        placementEvent(placed, replaced, true).callEvent();
        assertRemoved(original);
        Point replacement = register(anchor, x, 1);
        require(!original.uuid().equals(replacement.uuid()), "the replacement registers with a different UUID");
        assertPreserved(replacement);
    }

    private BlockPlaceEvent placementEvent(Block placed, BlockState replaced, boolean canBuild) {
        return new BlockPlaceEvent(placed, replaced, placed.getRelative(BlockFace.DOWN), ItemStack.of(placed.getType()),
                placementActor(), canBuild, EquipmentSlot.HAND);
    }

    private Player placementActor() {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> new UUID(0, 1);
                    case "getName" -> "PlacementProbe";
                    case "getWorld" -> world;
                    case "hasPermission" -> false;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private Block place(boolean anchor, int x) {
        return anchor ? RegistrationQuotaProbe.placeAnchor(world, x) : RegistrationQuotaProbe.placeBed(world, x);
    }

    private Point register(boolean anchor, int x, int ownerCount) throws Exception {
        Block block = place(anchor, x);
        String uuid = UUID.randomUUID().toString();
        String coords = x + ":" + block.getY() + ":" + block.getZ();
        if (anchor) {
            var database = plugin.getDataFolder().toPath().resolve("respawn-points.db");
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var statement = db.prepareStatement(
                    "INSERT INTO respawn_anchors (anchor_uuid, location_key) VALUES (?, ?)")) {
                statement.setString(1, uuid);
                statement.setString(2, world.getName() + ";" + coords.replace(':', ';'));
                statement.executeUpdate();
            }
        } else {
            plugin.getBedBlockStore().bind(world.key(), x, block.getY(), block.getZ(), uuid);
        }
        List<UUID> owners = new ArrayList<>();
        String name = "Explosion probe " + x;
        for (int index = 0; index < ownerCount; index++) {
            UUID owner = UUID.randomUUID();
            var data = new PlayerBedsData();
            var type = anchor ? BedData.RespawnPointType.ANCHOR : BedData.RespawnPointType.BED;
            data.getPlayerBedData().put(uuid, new BedData(type, name, block.getType(), coords, coords, world.getName(),
                    0L, true));
            require(store.savePlayerBeds(owner, data), "test ownership saved");
            owners.add(owner);
        }
        var invite = store.createShareInvite(owners.getFirst(), "Owner", UUID.randomUUID(), "Recipient", uuid,
                false, System.currentTimeMillis() + 60_000L);
        require(invite != null, "test invite saved");
        return new Point(block, anchor, uuid, name, owners, invite.inviteId());
    }

    private void assertPreserved(Point point) throws Exception {
        require(point.uuid().equals(BedsUtils.readRespawnPointUuid(point.block(), point.anchor())), "registry ID survived");
        require(store.getShareInvite(point.inviteId()) != null, "invite survived");
        for (UUID owner : point.owners()) {
            require(store.readOwnedPoint(owner, point.uuid()) != null, "ownership survived");
            require(store.readPendingMessages(owner).isEmpty(), "no disappearance notice was queued");
        }
    }

    private void assertRemoved(Point point) throws Exception {
        require(BedsUtils.readRespawnPointUuid(point.block(), point.anchor()) == null, "old registry ID was cleared");
        require(store.getShareInvite(point.inviteId()) == null, "the old invite was invalidated");
        for (UUID owner : point.owners()) {
            require(store.readOwnedPoint(owner, point.uuid()) == null, "the destroyed point was removed for every owner");
            var notices = store.readPendingMessages(owner);
            require(notices.size() == 1 && notices.getFirst().message().contains(point.name()),
                    "each offline owner receives one notice naming the lost point");
        }
    }

    // Invoke the pinned Paper server's real origin paths while the probe compiles against the public API.
    private void explodeOrigin(Point point) throws Exception {
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        Class<?> posType = Class.forName("net.minecraft.core.BlockPos");
        Object pos = posType.getConstructor(int.class, int.class, int.class)
                .newInstance(point.block().getX(), point.block().getY(), point.block().getZ());
        Object state = level.getClass().getMethod("getBlockState", posType).invoke(level, pos);
        Class<?> stateType = Class.forName("net.minecraft.world.level.block.state.BlockState");
        Object block = stateType.getMethod("getBlock").invoke(state);
        if (point.anchor()) {
            Method explode = block.getClass().getDeclaredMethod("explode", stateType,
                    Class.forName("net.minecraft.server.level.ServerLevel"), posType);
            explode.setAccessible(true);
            explode.invoke(block, state, level, pos);
        } else {
            Method explode = block.getClass().getDeclaredMethod("destroyOnUse", stateType,
                    Class.forName("net.minecraft.world.level.Level"), posType,
                    Class.forName("net.minecraft.world.entity.player.Player"));
            explode.setAccessible(true);
            explode.invoke(block, state, level, pos, null);
        }
    }

    private record Point(Block block, boolean anchor, String uuid, String name, List<UUID> owners, UUID inviteId) {
        Block foot() {
            return block.getRelative(BlockFace.WEST);
        }
    }
}
