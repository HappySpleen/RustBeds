package me.happy.rustbeds.listeners;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.utils.PlayerBedStore.DestroyedPoint;
import me.happy.rustbeds.utils.StrawBeds;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static me.happy.rustbeds.utils.BedsUtils.checkIfIsRespawnPoint;

public class BedDestroyedListener implements Listener {
    private final RustBeds plugin;
    private final Function<UUID, Player> connectedPlayer;

    public BedDestroyedListener(RustBeds plugin) {
        this(plugin, Bukkit::getPlayer);
    }

    BedDestroyedListener(RustBeds plugin, Function<UUID, Player> connectedPlayer) {
        this.plugin = plugin;
        this.connectedPlayer = connectedPlayer;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!(event instanceof StrawBeds.WearBreakEvent)) {
            removePointAt(event.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        removePointAt(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNaturalStrawBedBreak(BlockDestroyEvent event) {
        if (!(event instanceof StrawBeds.WearDestroyEvent) && event.getBlock().getType() == Material.STRAW_BED) {
            queueExplosionCleanup(captureLivePoint(event.getBlock()), List.of(), event);
        }
    }

    public void reconcileStrawBed(Block head, String uuid) {
        reconcile(List.of(DestroyedPoint.at(head, false, uuid)));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockExplode(BlockExplodeEvent event) {
        BlockState state = event.getExplodedBlockState();
        CapturedPoint origin = state.isPlaced() ? capturePoint(state.getBlock(), state.getBlockData()) : null;
        queueExplosionCleanup(origin, event.blockList(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        queueExplosionCleanup(null, event.blockList(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (!event.canBuild()) {
            return;
        }
        Set<Block> positions = new LinkedHashSet<>();
        List<BlockState> replaced = event instanceof BlockMultiPlaceEvent multi
                ? multi.getReplacedBlockStates() : List.of(event.getBlockReplacedState());
        for (BlockState state : replaced) {
            addPlacementPositions(positions, state.getBlock(), state.getBlockData());
            addPlacementPositions(positions, state.getBlock(), state.getBlock().getBlockData());
        }
        addPlacementPositions(positions, event.getBlockPlaced(), event.getBlockPlaced().getBlockData());

        Set<DestroyedPoint> bindings = new LinkedHashSet<>();
        for (Block position : positions) {
            addBinding(bindings, position, false);
            addBinding(bindings, position, true);
        }
        reconcile(bindings);
    }

    private void addBinding(Set<DestroyedPoint> bindings, Block position, boolean anchor) {
        DestroyedPoint binding = plugin.getPlayerBedStore().captureDestroyedPoint(position, anchor);
        if (binding != null) {
            bindings.add(binding);
        }
    }

    private void addPlacementPositions(Set<Block> positions, Block block, BlockData data) {
        if (data instanceof Bed bed) {
            positions.add(block);
            positions.add(block.getRelative(bed.getPart() == Bed.Part.HEAD
                    ? bed.getFacing().getOppositeFace() : bed.getFacing()));
        } else if (data instanceof RespawnAnchor) {
            positions.add(block);
        }
    }

    private void queueExplosionCleanup(CapturedPoint origin, Collection<Block> blocks, Cancellable event) {
        List<CapturedPoint> collateral = event.isCancelled() ? List.of() : captureCollateral(blocks);
        if (origin == null && collateral.isEmpty()) {
            return;
        }

        // A failed capture must not resolve to a new registration made before the next-tick check.
        Set<DestroyedPoint> unresolved = new LinkedHashSet<>();
        if (origin != null && origin.binding().uuid() == null) {
            unresolved.add(origin.binding());
        }
        collateral.stream().map(CapturedPoint::binding).filter(point -> point.uuid() == null).forEach(unresolved::add);
        var store = plugin.getPlayerBedStore();
        store.holdUnresolvedExplosionCaptures(unresolved);
        Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                // Paper may have removed the origin before firing the event, including for a cancelled explosion.
                Set<DestroyedPoint> destroyed = new LinkedHashSet<>();
                if (origin != null && origin.isDestroyed()) {
                    destroyed.add(origin.binding());
                }
                if (!event.isCancelled()) {
                    collateral.stream().filter(CapturedPoint::isDestroyed).map(CapturedPoint::binding)
                            .forEach(destroyed::add);
                }
                reconcile(destroyed);
            } finally {
                store.releaseUnresolvedExplosionCaptures(unresolved);
            }
        });
    }

    private List<CapturedPoint> captureCollateral(Collection<Block> blocks) {
        List<CapturedPoint> collateral = new ArrayList<>();
        for (Block block : blocks) {
            CapturedPoint point = captureLivePoint(block);
            if (point != null) {
                collateral.add(point);
            }
        }
        return collateral;
    }

    private void removePointAt(Block block) {
        CapturedPoint point = captureLivePoint(block);
        if (point != null) {
            reconcile(List.of(point.binding()));
        }
    }

    private CapturedPoint captureLivePoint(Block block) {
        return checkIfIsRespawnPoint(block) == null ? null : capturePoint(block, block.getBlockData());
    }

    private CapturedPoint capturePoint(Block block, BlockData data) {
        Block point;
        boolean anchor = data instanceof RespawnAnchor;
        if (anchor) {
            point = block;
        } else if (data instanceof Bed bed) {
            point = bed.getPart() == Bed.Part.HEAD ? block : block.getRelative(bed.getFacing());
        } else {
            return null;
        }

        DestroyedPoint binding = plugin.getPlayerBedStore().captureDestroyedPoint(point, anchor);
        return binding == null ? null : new CapturedPoint(binding, block, data);
    }

    private void reconcile(Collection<DestroyedPoint> points) {
        if (points.isEmpty()) {
            return;
        }
        plugin.getPlayerBedStore().recordDestroyedPoints(points);
        retryDestroyedPoints();
    }

    public void retryDestroyedPoints() {
        var store = plugin.getPlayerBedStore();
        var committed = store.retryDestroyedPointsWithBindings();
        StrawBeds strawBeds = plugin.getStrawBeds();
        if (strawBeds != null) {
            committed.bindings().forEach(strawBeds::onDestroyedPointCommitted);
        }
        committed.notices().forEach((owner, notices) -> {
            Player player = connectedPlayer.apply(owner);
            if (player != null) {
                PlayerJoinListener.deliverPendingMessages(store, player, notices);
            }
        });
    }

    private record CapturedPoint(DestroyedPoint binding, Block affectedBlock, BlockData originalData) {
        boolean isDestroyed() {
            var world = affectedBlock.getWorld();
            return Bukkit.getWorld(world.getUID()) == world && !isStillPresent();
        }

        private boolean isStillPresent() {
            if (originalData instanceof Bed original) {
                return affectedBlock.getBlockData() instanceof Bed bed && bed.getMaterial() == original.getMaterial()
                        && bed.getPart() == original.getPart() && bed.getFacing() == original.getFacing();
            }
            return affectedBlock.getType() == originalData.getMaterial();
        }
    }
}
