package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.sql.SQLException;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

import static me.happy.rustbeds.utils.BedsUtils.checkIfIsRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.checksIfBedExists;
import static me.happy.rustbeds.utils.BedsUtils.getMaxNumberOfBeds;
import static me.happy.rustbeds.utils.BedsUtils.getOrCreateRespawnPointUuid;
import static me.happy.rustbeds.utils.BedsUtils.readRespawnPointUuid;

public class PlayerUtils {

    private static final int RESPAWN_MENU_DARKNESS_TICKS = 20 * 60 * 60;

    static RustBeds plugin = RustBeds.getInstance();

    public static String locationToString(Location loc) {
        return loc.getWorld().getName() + ":" + loc.getX() + ":" + loc.getY() + ":" + loc.getZ()
                + ":" + loc.getYaw() + ":" + loc.getPitch();
    }

    public static Location stringToLocation(String locString) {
        String[] loc = locString.split(":");
        // Pending respawns saved by older versions only contain the world and coordinates.
        float yaw = loc.length >= 6 ? Float.parseFloat(loc[4]) : 0.0f;
        float pitch = loc.length >= 6 ? Float.parseFloat(loc[5]) : 0.0f;
        return new Location(Bukkit.getWorld(loc[0]), Double.parseDouble(loc[1]), Double.parseDouble(loc[2]),
                Double.parseDouble(loc[3]), yaw, pitch);
    }

    public static void setPropPlayer(Player p) {

        PersistentDataContainer playerData = p.getPersistentDataContainer();
        if (!playerData.has(PluginKeys.hasProp(), PersistentDataType.BOOLEAN)) {
            p.setInvulnerable(true);

            playerData.set(PluginKeys.isInvisible(), PersistentDataType.BOOLEAN, p.isInvisible());
            p.setInvisible(true);

            playerData.set(PluginKeys.canPickupItems(), PersistentDataType.BOOLEAN, p.getCanPickupItems());
            p.setCanPickupItems(false);

            if (plugin.getConfig().getBoolean("spawn-on-sky")) {
                playerData.set(PluginKeys.allowFly(), PersistentDataType.BOOLEAN, p.getAllowFlight());
                p.setAllowFlight(true);
                p.setFlying(true);
            }
            applyRespawnMenuDarkness(p);
            playerData.set(PluginKeys.lastWalkSpeed(), PersistentDataType.FLOAT, p.getWalkSpeed());
            p.setWalkSpeed(0);

            playerData.set(PluginKeys.hasProp(), PersistentDataType.BOOLEAN, true);
        }
    }

    public static void holdRespawnInSky(Player player) {
        setPropPlayer(player);

        PersistentDataContainer playerData = player.getPersistentDataContainer();
        if (!playerData.has(PluginKeys.respawnMenuGravity(), PersistentDataType.BOOLEAN)) {
            playerData.set(PluginKeys.respawnMenuGravity(), PersistentDataType.BOOLEAN, player.hasGravity());
        }
        player.setGravity(false);
        player.setVelocity(new Vector());
        player.setFallDistance(0);
    }

    public static void undoPropPlayer(Player p) {

        PersistentDataContainer playerData = p.getPersistentDataContainer();
        if (playerData.has(PluginKeys.hasProp(), PersistentDataType.BOOLEAN)) {
            playerData.remove(PluginKeys.hasProp());

            p.setInvulnerable(false);
            p.setInvisible(playerData.get(PluginKeys.isInvisible(), PersistentDataType.BOOLEAN));
            p.setCanPickupItems(playerData.get(PluginKeys.canPickupItems(), PersistentDataType.BOOLEAN));

            playerData.remove(PluginKeys.isInvisible());
            playerData.remove(PluginKeys.canPickupItems());

            p.setWalkSpeed(playerData.get(PluginKeys.lastWalkSpeed(), PersistentDataType.FLOAT));
            playerData.remove(PluginKeys.lastWalkSpeed());
            clearRespawnMenuDarkness(p);

            Boolean allowedFlight = playerData.get(PluginKeys.allowFly(), PersistentDataType.BOOLEAN);
            if (allowedFlight != null) {
                p.setFlying(false);
                p.setAllowFlight(allowedFlight);
                playerData.remove(PluginKeys.allowFly());
            }

            Boolean hadGravity = playerData.get(PluginKeys.respawnMenuGravity(), PersistentDataType.BOOLEAN);
            if (hadGravity != null) {
                p.setGravity(hadGravity);
                playerData.remove(PluginKeys.respawnMenuGravity());
            }

            p.closeInventory();
        }

    }

    private static void applyRespawnMenuDarkness(Player p) {
        p.addPotionEffect(new PotionEffect(PotionEffectType.DARKNESS, RESPAWN_MENU_DARKNESS_TICKS, 1,
                false, false, false));
        p.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, RESPAWN_MENU_DARKNESS_TICKS, 1,
                false, false, false));
    }

    private static void clearRespawnMenuDarkness(Player p) {
        p.removePotionEffect(PotionEffectType.DARKNESS);
        p.removePotionEffect(PotionEffectType.BLINDNESS);
    }

    public static Location getPlayerRespawnLoc(Player p) {
        Location loc = p.getLocation();
        PersistentDataContainer playerData = p.getPersistentDataContainer();
        if (playerData.has(PluginKeys.spawnLoc(), PersistentDataType.STRING)) {
            Location playerRespawnLocation = stringToLocation(
                    playerData.get(PluginKeys.spawnLoc(), PersistentDataType.STRING));
            if (playerRespawnLocation != null) {
                loc = playerRespawnLocation;
            }
        }
        return loc;
    }

    public static PlayerBedsData loadPlayerBedsData(Player p) {
        return loadPlayerBedsData((OfflinePlayer) p);
    }

    public static PlayerBedsData loadPlayerBedsData(OfflinePlayer player) {
        if (player == null) {
            return null;
        }

        plugin.getPlayerBedStore().importLegacyBeds(player);
        return loadPlayerBedsData(player.getUniqueId());
    }

    public static PlayerBedsData loadPlayerBedsData(UUID playerId) {
        if (playerId == null) {
            return null;
        }

        PlayerBedsData playerBedsData = plugin.getPlayerBedStore().loadPlayerBeds(playerId);
        if (playerBedsData != null && playerBedsData.normalizePrimarySelection()) {
            plugin.getPlayerBedStore().savePlayerBeds(playerId, playerBedsData);
        }
        return playerBedsData;
    }

    public static boolean savePlayerBedsData(Player p, PlayerBedsData playerBedsData) {
        return savePlayerBedsData(p.getUniqueId(), playerBedsData);
    }

    public static boolean savePlayerBedsData(OfflinePlayer player, PlayerBedsData playerBedsData) {
        return player != null && savePlayerBedsData(player.getUniqueId(), playerBedsData);
    }

    public static boolean savePlayerBedsData(UUID playerId, PlayerBedsData playerBedsData) {
        return playerId != null && plugin.getPlayerBedStore().savePlayerBeds(playerId, playerBedsData);
    }

    public static void sendStorageFailure(Player player) {
        player.sendMessage(ChatColor.RED + plugin.message("respawn-point-storage-failed",
                "Could not save the respawn point change. Please try again."));
    }

    public static void sendStorageFailure(Player player, SQLException exception) {
        plugin.getLogger().warning("Respawn point storage operation failed for " + player.getUniqueId() + ": "
                + exception.getMessage());
        sendStorageFailure(player);
    }

    public static void sendLegacyImportFailure(Player player) {
        player.sendMessage(ChatColor.RED + plugin.message("respawn-point-legacy-import-failed",
                "Could not import your older respawn points. Contact a server administrator."));
    }

    public static int getPlayerBedsCount(Player player) throws SQLException {
        return getPlayerBedsCount(player, plugin.getPlayerBedStore().readPlayerBeds(player.getUniqueId()));
    }

    private static int getPlayerBedsCount(Player player, PlayerBedsData playerBedsData) {
        boolean linkWorlds = plugin.getConfig().getBoolean("link-worlds");
        World world = linkWorlds ? null : getPlayerRespawnLoc(player).getWorld();
        String worldName = world == null ? null : world.getName();
        int playerBedsCount = 0;
        for (Map.Entry<String, BedData> entry : playerBedsData.getPlayerBedData().entrySet()) {
            BedData bedData = entry.getValue();
            if (bedData == null || (!linkWorlds && !bedData.getBedWorld().equalsIgnoreCase(worldName))) {
                continue;
            }

            if (checksIfBedExists(bedData, entry.getKey()) != BedsUtils.Presence.ABSENT) {
                playerBedsCount++;
            }
        }
        return playerBedsCount;
    }

    public static void registerRespawnPoint(Player player, Block block, BedData.RespawnPointType type) {
        Block point = checkIfIsRespawnPoint(block);
        boolean anchor = type == BedData.RespawnPointType.ANCHOR;
        if (point == null || anchor != (point.getType() == Material.RESPAWN_ANCHOR)) {
            return;
        }

        UUID playerId = player.getUniqueId();
        PlayerBedStore store = plugin.getPlayerBedStore();
        try {
            // Startup and join handle legacy migration. Quota checks only read saved rows.
            PlayerBedsData savedPoints = store.readPlayerBeds(playerId);
            if (savedPoints.getPlayerBedData().isEmpty() && store.hasPendingLegacyBeds(player)) {
                sendLegacyImportFailure(player);
                return;
            }
            String uuid = readRespawnPointUuid(point);
            if (uuid != null && savedPoints.hasBed(uuid)) {
                return;
            }
            if (getPlayerBedsCount(player, savedPoints) >= getMaxNumberOfBeds(player)) {
                player.sendMessage(ChatColor.RED + plugin.message("max-beds-message",
                        "You have reached the maximum amount of saved beds."));
                return;
            }
            if (uuid != null && plugin.getConfig().getBoolean("exclusive-bed")
                    && store.hasOwnerOtherThan(uuid, playerId)) {
                player.sendMessage(ChatColor.RED + plugin.message(
                        anchor ? "anchor-already-has-owner" : "bed-already-has-owner",
                        anchor ? "This respawn anchor already belongs to another player."
                                : "This bed already belongs to another player."));
                return;
            }
            if (uuid == null) {
                uuid = getOrCreateRespawnPointUuid(point, UUID.randomUUID().toString());
                if (uuid == null) {
                    throw new SQLException("Could not assign a UUID to the respawn point");
                }
            }

            savedPoints.setNewRespawnPoint(player, block, uuid, type);
            store.writePlayerBeds(playerId, savedPoints);
            String message = plugin.registrationSuccessMessage(type);
            player.sendMessage(anchor ? ChatColor.YELLOW + message : message);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not register a respawn point for " + playerId, exception);
            player.sendMessage(ChatColor.RED + plugin.message("respawn-point-registration-unavailable",
                    "Could not register this respawn point. Please try again later."));
        }
    }

    public static String getOfflinePlayerName(OfflinePlayer player) {
        if (player == null) {
            return "Unknown player";
        }

        Player onlinePlayer = player.getPlayer();
        if (onlinePlayer != null && onlinePlayer.getName() != null && !onlinePlayer.getName().isBlank()) {
            return onlinePlayer.getName();
        }

        String playerName = player.getName();
        if (playerName != null && !playerName.isBlank()) {
            return playerName;
        }

        return player.getUniqueId().toString();
    }

    public static Comparator<OfflinePlayer> offlinePlayerListComparator() {
        return Comparator.comparing((OfflinePlayer player) -> !isOnlinePlayer(player))
                .thenComparing(PlayerUtils::getOfflinePlayerName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(player -> player == null ? "" : player.getUniqueId().toString());
    }

    public static boolean isOnlinePlayer(OfflinePlayer player) {
        return player != null && player.isOnline();
    }

}
