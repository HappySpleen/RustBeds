package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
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
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static me.happy.rustbeds.utils.BedsUtils.checkIfIsRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.readRespawnPointUuid;

public class BedDestroyedListener implements Listener {
    private final RustBeds plugin;

    public BedDestroyedListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        removePointAt(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        removePointAt(event.getBlock());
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
        if (event.canBuild()) {
            // The new bed or anchor must get a new identity when it is registered.
            removePointAt(event.getBlockPlaced());
        }
    }

    private void queueExplosionCleanup(CapturedPoint origin, Collection<Block> blocks, Cancellable event) {
        Map<String, List<CapturedPoint>> collateral = event.isCancelled() ? Map.of() : captureCollateral(blocks);
        if (origin == null && collateral.isEmpty()) {
            return;
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            // Paper may have removed the origin before firing the event, including for a cancelled explosion.
            boolean originDestroyed = origin != null && origin.isDestroyed();
            if (originDestroyed) {
                notifyOwners(origin);
            }
            if (!event.isCancelled()) {
                collateral.forEach((uuid, pieces) -> {
                    if (!originDestroyed || !origin.uuid().equals(uuid)) {
                        pieces.stream().filter(CapturedPoint::isDestroyed).findFirst().ifPresent(this::notifyOwners);
                    }
                });
            }
        });
    }

    private Map<String, List<CapturedPoint>> captureCollateral(Collection<Block> blocks) {
        Map<String, List<CapturedPoint>> collateral = new LinkedHashMap<>();
        for (Block block : blocks) {
            CapturedPoint point = captureLivePoint(block);
            if (point != null) {
                // Retain each affected half so either confirmed loss removes the shared registry entry.
                collateral.computeIfAbsent(point.uuid(), ignored -> new ArrayList<>(2)).add(point);
            }
        }
        return collateral;
    }

    private void removePointAt(Block block) {
        CapturedPoint point = captureLivePoint(block);
        if (point != null) {
            notifyOwners(point);
        }
    }

    private CapturedPoint captureLivePoint(Block block) {
        return checkIfIsRespawnPoint(block) == null ? null : capturePoint(block, block.getBlockData());
    }

    private CapturedPoint capturePoint(Block block, BlockData data) {
        Block point;
        BlockFace facing;
        Bed.Part part;
        if (data instanceof Bed bed) {
            facing = bed.getFacing();
            part = bed.getPart();
            point = part == Bed.Part.HEAD ? block : block.getRelative(facing);
        } else if (data instanceof RespawnAnchor) {
            facing = null;
            part = null;
            point = block;
        } else {
            return null;
        }

        try {
            String uuid = readRespawnPointUuid(point, data.getMaterial() == Material.RESPAWN_ANCHOR);
            return uuid == null ? null : new CapturedPoint(point, block, uuid, data.getMaterial(), facing, part);
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not read respawn point UUID at " + point.getLocation() + ": "
                    + exception.getMessage());
            return null;
        }
    }

    private void notifyOwners(CapturedPoint point) {
        Map<UUID, BedData> removed;
        try {
            removed = plugin.getPlayerBedStore().removeDestroyedPoint(point.uuid(), point.isAnchor());
        } catch (SQLException exception) {
            plugin.getLogger().warning("Could not remove destroyed respawn point " + point.uuid() + ": "
                    + exception.getMessage());
            return;
        }

        for (var entry : removed.entrySet()) {
            UUID ownerId = entry.getKey();
            String message = buildDestroyedMessage(entry.getValue(), point.registeredBlock().getLocation());
            Player owner = Bukkit.getPlayer(ownerId);
            if (owner == null || !owner.isConnected()) {
                plugin.getPlayerBedStore().queuePendingMessage(ownerId, message);
            } else {
                owner.sendMessage(message);
            }
        }
    }

    private record CapturedPoint(Block registeredBlock, Block affectedBlock, String uuid, Material material,
                                 BlockFace facing, Bed.Part part) {
        boolean isAnchor() {
            return material == Material.RESPAWN_ANCHOR;
        }

        boolean isDestroyed() {
            var world = affectedBlock.getWorld();
            return Bukkit.getWorld(world.getUID()) == world && !isStillPresent();
        }

        private boolean isStillPresent() {
            if (isAnchor()) {
                return affectedBlock.getType() == material;
            }
            return affectedBlock.getBlockData() instanceof Bed bed && bed.getMaterial() == material
                    && bed.getPart() == part && bed.getFacing() == facing;
        }
    }

    private String buildDestroyedMessage(BedData bedData, Location location) {
        if (bedData.hasCustomName()) {
            return ChatColor.RED + plugin.message(
                    bedData.isRespawnAnchor() ? "anchor-destroyed-message" : "bed-destroyed-message",
                    bedData.isRespawnAnchor()
                            ? "Your saved respawn anchor {1} was destroyed and removed."
                            : "Your saved bed {1} was destroyed and removed.")
                    .replace("{1}", bedData.getBedName());
        }

        return buildLocationDestroyedMessage(location, bedData.isRespawnAnchor());
    }

    private String buildLocationDestroyedMessage(Location location, boolean respawnAnchor) {
        String worldName = location.getWorld() == null ? "unknown" : location.getWorld().getName();
        return ChatColor.RED + plugin.message(
                respawnAnchor ? "anchor-destroyed-message-location" : "bed-destroyed-message-location",
                respawnAnchor
                        ? "Your saved respawn anchor at {1} in {2} was destroyed and removed."
                        : "Your saved bed at {1} in {2} was destroyed and removed.")
                .replace("{1}", formatCoords(location))
                .replace("{2}", worldName);
    }

    private String formatCoords(Location location) {
        return "X: " + location.getBlockX() + " Y: " + location.getBlockY() + " Z: " + location.getBlockZ();
    }

}
