package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;

public class BedsUtils {
    static RustBeds plugin = RustBeds.getInstance();
    private static final Map<HeldChunk, Integer> POINT_CHUNK_HOLDS = new HashMap<>();

    public static BedData removePlayerBed(String uuid, OfflinePlayer player) throws SQLException {
        return player == null ? null : plugin.getPlayerBedStore().removePlayerBed(player.getUniqueId(), uuid);
    }

    public enum Presence {
        PRESENT,
        ABSENT,
        UNVERIFIABLE
    }

    public record PointInspection(Presence presence, BlockData blockData, boolean chunkUnloaded) {
        private PointInspection(Presence presence, BlockData blockData) {
            this(presence, blockData, false);
        }
    }

    public static Presence checksIfBedExists(BedData savedPoint, String uuid) {
        // Loading a chunk during a quota check can run the legacy bed data fixer.
        return inspectLoadedRespawnPoint(savedPoint, uuid).presence();
    }

    public static Presence verifyRespawnPoint(BedData savedPoint, String uuid) {
        return inspectRespawnPoint(savedPoint, uuid).presence();
    }

    public static PointInspection inspectLoadedRespawnPoint(BedData savedPoint, String uuid) {
        return inspectRespawnPoint(savedPoint, uuid, false);
    }

    public static PointInspection inspectRespawnPoint(BedData savedPoint, String uuid) {
        return inspectRespawnPoint(savedPoint, uuid, true);
    }

    private static PointInspection inspectRespawnPoint(BedData savedPoint, String uuid, boolean loadChunks) {
        Location location = savedPoint.getBedLocation();
        if (location == null || !location.isWorldLoaded()) {
            return new PointInspection(Presence.UNVERIFIABLE, null);
        }
        World world = location.getWorld();
        if (!loadChunks && !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            return new PointInspection(Presence.UNVERIFIABLE, null, true);
        }
        Block block = world.getBlockAt(location);
        BlockData data = block.getBlockData();
        Block point = null;
        if (savedPoint.isRespawnAnchor()) {
            if (data instanceof RespawnAnchor) {
                point = block;
            }
        } else if (data instanceof Bed bed && (data.getMaterial() == Material.STRAW_BED) == savedPoint.isStrawBed()) {
            BlockFace counterpart = counterpartDirection(bed);
            if (!loadChunks && !world.isChunkLoaded((block.getX() + counterpart.getModX()) >> 4,
                    (block.getZ() + counterpart.getModZ()) >> 4)) {
                return new PointInspection(Presence.UNVERIFIABLE, null, true);
            }
            point = getCompleteBedHead(block, bed);
        }
        if (point == null) {
            return new PointInspection(Presence.ABSENT, null);
        }
        try {
            if (uuid.equalsIgnoreCase(readRespawnPointUuid(point, savedPoint.isRespawnAnchor()))) {
                return new PointInspection(Presence.PRESENT, data);
            }
            return new PointInspection(Presence.ABSENT, null);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.FINE, "Could not verify respawn point " + uuid, exception);
            return new PointInspection(Presence.UNVERIFIABLE, null);
        }
    }

    /** Include the neighboring collision shapes needed to verify a safe landing on the death screen. */
    public static boolean waitForRespawnArea(BedData point, BooleanSupplier current, Runnable retry) {
        var chunks = RespawnSafetyUtils.requestNearbyChunks(point.getBedLocation());
        if (chunks == null) {
            return false;
        }
        resumeAfterChunks(chunks, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), () -> {
            if (current.getAsBoolean()) {
                retry.run();
            }
        });
        return true;
    }

    /** Waits for existing chunks containing the selected point and, for a bed, its other half. */
    public static boolean waitForPointPresence(BedData point, BooleanSupplier isCurrent, Runnable retry) {
        Location location = point.getBedLocation();
        if (location == null || !location.isWorldLoaded()) {
            return false;
        }

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Runnable retryIfCurrent = () -> {
            if (isCurrent.getAsBoolean()) {
                retry.run();
            }
        };
        CompletableFuture<Void> chunk = RespawnSafetyUtils.requestExistingChunks(location, 0);
        if (chunk != null) {
            resumeAfterChunks(chunk, deadline, () -> {
                if (isCurrent.getAsBoolean() && !waitForOtherBedHalf(point, location, deadline, retryIfCurrent)) {
                    retry.run();
                }
            });
            return true;
        }
        return waitForOtherBedHalf(point, location, deadline, retryIfCurrent);
    }

    private static boolean waitForOtherBedHalf(BedData point, Location location, long deadline, Runnable retry) {
        if (point.isRespawnAnchor() || !location.isWorldLoaded() || System.nanoTime() >= deadline) {
            return false;
        }
        int x = location.getBlockX();
        int z = location.getBlockZ();
        if ((x & 15) != 0 && (x & 15) != 15 && (z & 15) != 0 && (z & 15) != 15) {
            return false;
        }
        World world = location.getWorld();
        if (!world.isChunkLoaded(x >> 4, z >> 4) || !(world.getBlockAt(location).getBlockData() instanceof Bed bed)) {
            return false;
        }
        BlockFace other = counterpartDirection(bed);
        Location otherHalf = location.clone().add(other.getModX(), 0, other.getModZ());
        if (world.isChunkLoaded(otherHalf.getBlockX() >> 4, otherHalf.getBlockZ() >> 4)) {
            return false;
        }

        // Paper may release the first async load before the second half finishes loading.
        HeldChunk firstHalf = new HeldChunk(world, x >> 4, z >> 4);
        boolean held = holdLoadedChunk(firstHalf);
        var chunk = RespawnSafetyUtils.requestExistingChunks(otherHalf, 0);
        if (chunk == null) {
            if (held) {
                releaseChunk(firstHalf);
            }
            return false;
        }
        resumeAfterChunks(chunk, deadline, () -> {
            try {
                retry.run();
            } finally {
                if (held) {
                    releaseChunk(firstHalf);
                }
            }
        });
        return true;
    }

    /** Paper can unload one half while an adjacent chunk is still arriving. Only pin existing, loaded terrain. */
    static final class TerrainHold {
        private final ArrayList<HeldChunk> held = new ArrayList<>();
        private boolean finished;

        void retain(World world, int x, int z) {
            if (!finished && plugin.isEnabled() && world.isChunkLoaded(x, z)) {
                var chunk = new HeldChunk(world, x, z);
                if (holdLoadedChunk(chunk)) {
                    held.add(chunk);
                }
            }
        }

        void finish() {
            finished = true;
            if (!held.isEmpty() && plugin.isEnabled()) {
                // The teleport provider rechecks the destination on the next tick.
                Bukkit.getScheduler().runTaskLater(plugin, () -> held.forEach(BedsUtils::releaseChunk), 2L);
            }
        }
    }

    private static boolean holdLoadedChunk(HeldChunk chunk) {
        Integer holds = POINT_CHUNK_HOLDS.get(chunk);
        if (holds == null && !chunk.world().addPluginChunkTicket(chunk.x(), chunk.z(), plugin)) {
            // A ticket held by another plugin operation already keeps this chunk present.
            return false;
        }
        POINT_CHUNK_HOLDS.put(chunk, holds == null ? 1 : holds + 1);
        return true;
    }

    private static void releaseChunk(HeldChunk chunk) {
        int remaining = POINT_CHUNK_HOLDS.getOrDefault(chunk, 1) - 1;
        if (remaining == 0) {
            POINT_CHUNK_HOLDS.remove(chunk);
            if (Bukkit.getWorld(chunk.world().getUID()) == chunk.world()) {
                chunk.world().removePluginChunkTicket(chunk.x(), chunk.z(), plugin);
            }
        } else {
            POINT_CHUNK_HOLDS.put(chunk, remaining);
        }
    }

    public static void releasePointChunkHolds() {
        for (HeldChunk chunk : POINT_CHUNK_HOLDS.keySet()) {
            if (Bukkit.getWorld(chunk.world().getUID()) == chunk.world()) {
                chunk.world().removePluginChunkTicket(chunk.x(), chunk.z(), plugin);
            }
        }
        POINT_CHUNK_HOLDS.clear();
    }

    private record HeldChunk(World world, int x, int z) {
    }

    private static void resumeAfterChunks(CompletableFuture<Void> chunks, long deadline, Runnable retry) {
        chunks.orTimeout(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS).whenComplete((ignored, failure) -> {
            if (plugin.isEnabled()) {
                if (Bukkit.isPrimaryThread()) {
                    retry.run();
                } else {
                    Bukkit.getScheduler().runTask(plugin, retry);
                }
            }
        });
    }

    public static Block checkIfIsBed(Block block) {
        return block != null && block.getBlockData() instanceof Bed bed ? getBedHead(block, bed) : null;
    }

    private static Block getBedHead(Block block, Bed bed) {
        if (bed.getPart() == Bed.Part.HEAD) {
            return block;
        }
        Block head = block.getRelative(bed.getFacing());
        if (!(head.getBlockData() instanceof Bed headData) || headData.getMaterial() != bed.getMaterial()
                || headData.getPart() != Bed.Part.HEAD || headData.getFacing() != bed.getFacing()) {
            return null;
        }
        return head;
    }

    public static Block getRegistrationPoint(Block block, BedData.RespawnPointType type) {
        if (block == null) {
            return null;
        }
        BlockData data = block.getBlockData();
        if (type == BedData.RespawnPointType.ANCHOR) {
            return data instanceof RespawnAnchor ? block : null;
        }
        boolean straw = type == BedData.RespawnPointType.STRAW_BED;
        return data instanceof Bed bed && (data.getMaterial() == Material.STRAW_BED) == straw
                ? getCompleteBedHead(block, bed) : null;
    }

    private static Block getCompleteBedHead(Block block, Bed bed) {
        Block other = block.getRelative(counterpartDirection(bed));
        if (!(other.getBlockData() instanceof Bed half) || half.getMaterial() != bed.getMaterial()
                || half.getFacing() != bed.getFacing() || half.getPart() == bed.getPart()) {
            return null;
        }
        return bed.getPart() == Bed.Part.HEAD ? block : other;
    }

    private static BlockFace counterpartDirection(Bed bed) {
        return bed.getPart() == Bed.Part.HEAD ? bed.getFacing().getOppositeFace() : bed.getFacing();
    }

    public static Block checkIfIsRespawnPoint(Block block) {
        if (block == null) {
            return null;
        }

        Block bed = checkIfIsBed(block);
        if (bed != null) {
            return bed;
        }

        return block.getBlockData() instanceof RespawnAnchor ? block : null;
    }

    static String readRespawnPointUuid(Connection db, Block point, boolean anchor) throws SQLException {
        return anchor ? RespawnAnchorStore.readAnchorUuid(db, point.getLocation()) : BedBlockStore.readUuid(db, point);
    }

    static void bindRespawnPointUuid(Connection db, Block point, boolean anchor, String uuid) throws SQLException {
        if (anchor) {
            RespawnAnchorStore.bind(db, point.getLocation(), uuid);
        } else {
            BedBlockStore.bind(db, point, uuid);
        }
    }

    public static String getRespawnPointUuid(Block block) {
        Block point = checkIfIsRespawnPoint(block);
        if (point == null) {
            return null;
        }
        try {
            return readRespawnPointUuid(point);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not read respawn point UUID at " + point.getLocation(),
                    exception);
            return null;
        }
    }

    static String readRespawnPointUuid(Block point) throws SQLException {
        return readRespawnPointUuid(point, point.getType() == Material.RESPAWN_ANCHOR);
    }

    public static String readRespawnPointUuid(Block point, boolean anchor) throws SQLException {
        String uuid = anchor ? plugin.getRespawnAnchorStore().readAnchorUuid(point.getLocation())
                : plugin.getBedBlockStore().readUuid(point);
        plugin.getPlayerBedStore().checkRespawnPointBinding(point, anchor, uuid);
        return uuid;
    }

    public static boolean consumeRespawnAnchorCharge(BedData savedRespawnPoint, String selectedUuid) {
        if (selectedUuid == null || savedRespawnPoint == null || !savedRespawnPoint.isRespawnAnchor()) {
            return false;
        }

        Location anchorLocation = savedRespawnPoint.getBedLocation();
        if (anchorLocation == null || !anchorLocation.isWorldLoaded()
                || !anchorLocation.getWorld().isChunkLoaded(anchorLocation.getBlockX() >> 4, anchorLocation.getBlockZ() >> 4)) {
            return false;
        }

        Block anchorBlock = anchorLocation.getWorld().getBlockAt(anchorLocation);
        if (!(anchorBlock.getBlockData() instanceof RespawnAnchor respawnAnchor)) {
            return false;
        }
        if (!selectedUuid.equalsIgnoreCase(getRespawnPointUuid(anchorBlock))) {
            return false;
        }
        if (respawnAnchor.getCharges() <= 0) {
            return false;
        }

        respawnAnchor.setCharges(respawnAnchor.getCharges() - 1);
        anchorBlock.setBlockData(respawnAnchor);
        return true;
    }

    public static int getMaxNumberOfBeds(Player player) {
        int maxBeds = plugin.getConfig().getInt("max-beds");
        int maxBedsByPerms = 0;
        for (PermissionAttachmentInfo perm : player.getEffectivePermissions()) {
            String permName = perm.getPermission();
            if (!perm.getValue()) {
                continue;
            }

            String maxCount = extractMaxCountOverride(permName);
            if (maxCount == null) {
                continue;
            }

            try {
                int max = Integer.parseInt(maxCount);
                if (max > 53) {
                    plugin.getLogger().warning("Permission " + permName
                            + " is invalid! Should be lower than 53. Value defaulted to 53, please remove this permission. Warning triggered by player "
                            + player.getName());
                    max = 53;
                }
                if (max > maxBedsByPerms) {
                    maxBedsByPerms = max;
                }
            } catch (Exception err) {
                plugin.getLogger().warning("Permission " + permName
                        + " is invalid! Should be a number after 'maxcount.'. Warning triggered by player "
                        + player.getName());
            }
        }
        if (maxBeds > 53) {
            plugin.getLogger().warning("Max bed count cant be over 53! Value defaulted to 53.");
            maxBeds = 53;
        }
        if (maxBedsByPerms > 0) {
            maxBeds = maxBedsByPerms;
        }
        return maxBeds;
    }

    public static int getRegistrationLimit(Player player, BedData.RespawnPointType type) {
        return type == BedData.RespawnPointType.STRAW_BED
                ? plugin.getConfig().getInt("straw-beds.max-beds") : getMaxNumberOfBeds(player);
    }

    private static String extractMaxCountOverride(String permissionName) {
        if (permissionName.startsWith(RustBeds.MAXCOUNT_PERMISSION_PREFIX)) {
            return permissionName.substring(RustBeds.MAXCOUNT_PERMISSION_PREFIX.length()).trim();
        }
        if (permissionName.startsWith(RustBeds.LEGACY_MAXCOUNT_PERMISSION_PREFIX)) {
            return permissionName.substring(RustBeds.LEGACY_MAXCOUNT_PERMISSION_PREFIX.length()).trim();
        }
        return null;
    }

}
