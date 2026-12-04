package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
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
import java.util.UUID;
import java.util.logging.Level;

public class BedsUtils {
    static RustBeds plugin = RustBeds.getInstance();

    public static BedData removePlayerBed(String uuid, OfflinePlayer player) throws SQLException {
        return player == null ? null : plugin.getPlayerBedStore().removePlayerBed(player.getUniqueId(), uuid);
    }

    public enum Presence {
        PRESENT,
        ABSENT,
        UNVERIFIABLE
    }

    public record PointInspection(Presence presence, BlockData blockData) {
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
            return new PointInspection(Presence.UNVERIFIABLE, null);
        }
        Block block = world.getBlockAt(location);
        BlockData data = block.getBlockData();
        Block point = null;
        if (savedPoint.isRespawnAnchor()) {
            if (data instanceof RespawnAnchor) {
                point = block;
            }
        } else if (data instanceof Bed bed) {
            BlockFace counterpart = counterpartDirection(bed);
            if (!loadChunks && !world.isChunkLoaded((block.getX() + counterpart.getModX()) >> 4,
                    (block.getZ() + counterpart.getModZ()) >> 4)) {
                return new PointInspection(Presence.UNVERIFIABLE, null);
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

    static Block getRegistrationPoint(Block block, BedData.RespawnPointType type) {
        if (block == null) {
            return null;
        }
        BlockData data = block.getBlockData();
        if (type == BedData.RespawnPointType.ANCHOR) {
            return data instanceof RespawnAnchor ? block : null;
        }
        return data instanceof Bed bed ? getCompleteBedHead(block, bed) : null;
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

    // The caller supplies the captured type at the registered position, which may now be air.
    public static String readRespawnPointUuid(Block point, boolean anchor) throws SQLException {
        if (anchor) {
            return plugin.getRespawnAnchorStore().readAnchorUuid(point.getLocation());
        }
        return plugin.getBedBlockStore().readUuid(point);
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
