package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;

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

    public static Presence checksIfBedExists(BedData savedPoint, String uuid) {
        // Loading a chunk during a quota check can run the legacy bed data fixer.
        return verifyRespawnPoint(savedPoint, uuid, false);
    }

    public static Presence verifyRespawnPoint(BedData savedPoint, String uuid) {
        return verifyRespawnPoint(savedPoint, uuid, true);
    }

    private static Presence verifyRespawnPoint(BedData savedPoint, String uuid, boolean loadChunks) {
        Location location = savedPoint.getBedLocation();
        if (location == null || location.getWorld() == null) {
            return Presence.UNVERIFIABLE;
        }

        World world = location.getWorld();
        if (!loadChunks && !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
            return Presence.UNVERIFIABLE;
        }
        Block block = world.getBlockAt(location);
        if (!savedPoint.isRespawnAnchor() && !loadChunks
                && block.getBlockData() instanceof Bed bed && bed.getPart() == Bed.Part.FOOT
                && !world.isChunkLoaded((block.getX() + bed.getFacing().getModX()) >> 4,
                        (block.getZ() + bed.getFacing().getModZ()) >> 4)) {
            return Presence.UNVERIFIABLE;
        }

        Block point = savedPoint.isRespawnAnchor()
                ? (block.getType() == Material.RESPAWN_ANCHOR ? block : null)
                : checkIfIsBed(block);
        if (point == null) {
            return Presence.ABSENT;
        }

        try {
            return uuid.equalsIgnoreCase(readRespawnPointUuid(point)) ? Presence.PRESENT : Presence.ABSENT;
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.FINE, "Could not verify respawn point " + uuid, exception);
            return Presence.UNVERIFIABLE;
        }
    }

    public static Block checkIfIsBed(Block block) {
        if (block != null && block.getBlockData() instanceof Bed bedPart) {
            if (bedPart.getPart() == Bed.Part.FOOT) {
                Block head = block.getRelative(bedPart.getFacing());
                if (head.getType() != block.getType()
                        || !(head.getBlockData() instanceof Bed headData)
                        || headData.getPart() != Bed.Part.HEAD
                        || headData.getFacing() != bedPart.getFacing()) {
                    return null;
                }
                return head;
            }
            return block;
        }
        return null;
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

    static String getOrCreateRespawnPointUuid(Block point, String generatedUuid) throws SQLException {
        if (point.getType() == Material.RESPAWN_ANCHOR) {
            return plugin.getRespawnAnchorStore().getOrCreateAnchorUuid(point.getLocation(), generatedUuid);
        }
        return plugin.getBedBlockStore().getOrCreateUuid(point, generatedUuid);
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
        if (point.getType() == Material.RESPAWN_ANCHOR) {
            return plugin.getRespawnAnchorStore().readAnchorUuid(point.getLocation());
        }
        return plugin.getBedBlockStore().readUuid(point);
    }

    public static int getRespawnAnchorCharges(BedData savedRespawnPoint) {
        if (savedRespawnPoint == null || !savedRespawnPoint.isRespawnAnchor()) {
            return 0;
        }

        Location anchorLocation = savedRespawnPoint.getBedLocation();
        if (anchorLocation == null || anchorLocation.getWorld() == null) {
            return 0;
        }

        Block anchorBlock = anchorLocation.getWorld().getBlockAt(anchorLocation);
        if (!(anchorBlock.getBlockData() instanceof RespawnAnchor respawnAnchor)) {
            return 0;
        }

        return respawnAnchor.getCharges();
    }

    public static int getRespawnAnchorMaxCharges(BedData savedRespawnPoint) {
        if (savedRespawnPoint == null || !savedRespawnPoint.isRespawnAnchor()) {
            return 0;
        }

        Location anchorLocation = savedRespawnPoint.getBedLocation();
        if (anchorLocation == null || anchorLocation.getWorld() == null) {
            return 0;
        }

        Block anchorBlock = anchorLocation.getWorld().getBlockAt(anchorLocation);
        if (!(anchorBlock.getBlockData() instanceof RespawnAnchor respawnAnchor)) {
            return 0;
        }

        return respawnAnchor.getMaximumCharges();
    }

    public static boolean consumeRespawnAnchorCharge(BedData savedRespawnPoint, String uuid) {
        if (savedRespawnPoint == null || !savedRespawnPoint.isRespawnAnchor()) {
            return false;
        }

        Location anchorLocation = savedRespawnPoint.getBedLocation();
        if (anchorLocation == null || anchorLocation.getWorld() == null) {
            return false;
        }

        Block anchorBlock = anchorLocation.getWorld().getBlockAt(anchorLocation);
        if (!(anchorBlock.getBlockData() instanceof RespawnAnchor respawnAnchor)) {
            return false;
        }
        if (!uuid.equalsIgnoreCase(getRespawnPointUuid(anchorBlock))) {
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
