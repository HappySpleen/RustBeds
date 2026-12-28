package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.PlayerBedStore.RegistrationStatus;
import org.bukkit.ChatColor;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.sql.SQLException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;

import static me.happy.rustbeds.utils.BedsUtils.checksIfBedExists;
import static me.happy.rustbeds.utils.BedsUtils.getRegistrationPoint;

public class PlayerUtils {

    private static final int RESPAWN_MENU_EFFECT_TICKS = 20 * 60 * 60;

    static RustBeds plugin = RustBeds.getInstance();

    public static String writePendingSpawn(Player player, PendingSpawn destination) {
        String encoded = destination.encode();
        player.getPersistentDataContainer().set(PluginKeys.spawnLoc(), PersistentDataType.STRING, encoded);
        return encoded;
    }

    public static String readPendingSpawn(Player player) {
        return savedProperty(player.getPersistentDataContainer(), PluginKeys.spawnLoc(), PersistentDataType.STRING);
    }

    public static void setPropPlayer(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        if (Boolean.TRUE.equals(savedProperty(data, PluginKeys.hasProp(), PersistentDataType.BOOLEAN))) {
            if (data.has(PluginKeys.isInvisible(), PersistentDataType.BOOLEAN)
                    && !data.has(PluginKeys.respawnMenuInvulnerability())) {
                return;
            }
            // Recover a legacy snapshot or an effect still awaiting cleanup before taking a new snapshot.
            undoPropPlayer(player);
        }

        boolean enableFlight = plugin.getConfig().getBoolean("spawn-on-sky");
        data.remove(PluginKeys.respawnMenuInvulnerability());
        data.set(PluginKeys.isInvisible(), PersistentDataType.BOOLEAN, player.isInvisible());
        data.set(PluginKeys.canPickupItems(), PersistentDataType.BOOLEAN, player.getCanPickupItems());
        data.set(PluginKeys.lastWalkSpeed(), PersistentDataType.FLOAT, player.getWalkSpeed());
        if (enableFlight) {
            data.set(PluginKeys.allowFly(), PersistentDataType.BOOLEAN, player.getAllowFlight());
            data.set(PluginKeys.respawnMenuFlying(), PersistentDataType.BOOLEAN, player.isFlying());
        }
        data.set(PluginKeys.hasProp(), PersistentDataType.BOOLEAN, true);

        player.setInvisible(true);
        player.setCanPickupItems(false);
        player.setWalkSpeed(0);
        if (enableFlight) {
            player.setAllowFlight(true);
            player.setFlying(true);
        }
        applyMenuEffect(player, data, PluginKeys.respawnMenuOwnsDarkness(), PotionEffectType.DARKNESS);
        applyMenuEffect(player, data, PluginKeys.respawnMenuOwnsBlindness(), PotionEffectType.BLINDNESS);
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

    public static void undoPropPlayer(Player player) {
        PersistentDataContainer data = player.getPersistentDataContainer();
        if (!Boolean.TRUE.equals(savedProperty(data, PluginKeys.hasProp(), PersistentDataType.BOOLEAN))) {
            return;
        }

        // Only older builds wrote the permanent flag. A saved true may include timed immunity.
        // Never promote that ambiguous value, or re-enable a flag someone else removed.
        NamespacedKey legacy = PluginKeys.respawnMenuInvulnerability();
        if (Boolean.FALSE.equals(savedProperty(data, legacy, PersistentDataType.BOOLEAN))
                && player.isMarkedInvulnerable()) {
            player.setInvulnerable(false);
        }
        data.remove(legacy);
        restoreProperty(data, PluginKeys.isInvisible(), PersistentDataType.BOOLEAN, player::setInvisible);
        restoreProperty(data, PluginKeys.canPickupItems(), PersistentDataType.BOOLEAN, player::setCanPickupItems);
        restoreProperty(data, PluginKeys.lastWalkSpeed(), PersistentDataType.FLOAT, speed -> {
            if (Float.isFinite(speed) && speed >= -1.0f && speed <= 1.0f) {
                player.setWalkSpeed(speed);
            }
        });
        restoreProperty(data, PluginKeys.allowFly(), PersistentDataType.BOOLEAN, player::setAllowFlight);
        restoreProperty(data, PluginKeys.respawnMenuFlying(), PersistentDataType.BOOLEAN, flying -> {
            if (!flying || player.getAllowFlight()) {
                player.setFlying(flying);
            }
        });
        restoreProperty(data, PluginKeys.respawnMenuGravity(), PersistentDataType.BOOLEAN, player::setGravity);

        boolean darknessCleared = clearMenuEffect(player, data, PluginKeys.respawnMenuOwnsDarkness(),
                PotionEffectType.DARKNESS);
        boolean blindnessCleared = clearMenuEffect(player, data, PluginKeys.respawnMenuOwnsBlindness(),
                PotionEffectType.BLINDNESS);
        if (darknessCleared && blindnessCleared) {
            data.remove(PluginKeys.hasProp());
        }
    }

    private static <T> T savedProperty(PersistentDataContainer data, NamespacedKey key, PersistentDataType<?, T> type) {
        return data.has(key, type) ? data.get(key, type) : null;
    }

    private static <T> void restoreProperty(PersistentDataContainer data, NamespacedKey key,
            PersistentDataType<?, T> type, Consumer<T> restore) {
        T value = savedProperty(data, key, type);
        if (value != null) {
            restore.accept(value);
        }
        data.remove(key);
    }

    private static void applyMenuEffect(Player player, PersistentDataContainer data, NamespacedKey ownership,
            PotionEffectType type) {
        // Preserve the existing effect, including its running duration and any hidden effects.
        if (player.getPotionEffect(type) != null) {
            return;
        }
        data.set(ownership, PersistentDataType.BOOLEAN, true);
        if (!player.addPotionEffect(new PotionEffect(type, RESPAWN_MENU_EFFECT_TICKS, 1, false, false, false))) {
            data.remove(ownership);
        }
    }

    private static boolean clearMenuEffect(Player player, PersistentDataContainer data, NamespacedKey ownership,
            PotionEffectType type) {
        if (Boolean.TRUE.equals(savedProperty(data, ownership, PersistentDataType.BOOLEAN))
                && isMenuEffect(player.getPotionEffect(type))) {
            player.removePotionEffect(type);
            if (isMenuEffect(player.getPotionEffect(type))) {
                return false;
            }
        }
        data.remove(ownership);
        return true;
    }

    private static boolean isMenuEffect(PotionEffect effect) {
        return effect != null && effect.getAmplifier() == 1
                && effect.getDuration() > 0 && effect.getDuration() <= RESPAWN_MENU_EFFECT_TICKS
                && !effect.isAmbient() && !effect.hasParticles() && !effect.hasIcon()
                && effect.getHiddenPotionEffect() == null;
    }

    public static String getRespawnWorldName(Player player) {
        PendingSpawn pending = PendingSpawn.decode(readPendingSpawn(player));
        return pending == null ? player.getWorld().getName() : pending.worldName();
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

        return plugin.getPlayerBedStore().loadPlayerBeds(playerId);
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
        return getPlayerBedsCount(player, plugin.getPlayerBedStore().readPlayerBeds(player.getUniqueId()), false);
    }

    static int getPlayerBedsCount(Player player, PlayerBedsData playerBedsData, boolean straw) {
        boolean linkWorlds = plugin.getConfig().getBoolean("link-worlds");
        return countSavedPoints(playerBedsData, linkWorlds ? null : getRespawnWorldName(player), straw);
    }

    static int countSavedPoints(PlayerBedsData playerBedsData, String worldName, boolean straw) {
        int playerBedsCount = 0;
        for (Map.Entry<String, BedData> entry : playerBedsData.getPlayerBedData().entrySet()) {
            BedData bedData = entry.getValue();
            if (bedData == null || bedData.isStrawBed() != straw
                    || (worldName != null && !bedData.getBedWorld().equalsIgnoreCase(worldName))) {
                continue;
            }

            if (checksIfBedExists(bedData, entry.getKey()) != BedsUtils.Presence.ABSENT) {
                playerBedsCount++;
            }
        }
        return playerBedsCount;
    }

    public static void registerRespawnPoint(Player player, Block block, BedData.RespawnPointType type) {
        boolean anchor = type == BedData.RespawnPointType.ANCHOR;
        boolean straw = type == BedData.RespawnPointType.STRAW_BED;
        if (block == null || block.getWorld() != player.getWorld() || !plugin.isWorldEnabled(block.getWorld().getName())
                || (anchor && !plugin.getConfig().getBoolean("respawn-anchors-enabled"))
                || (straw && !plugin.getConfig().getBoolean("straw-beds.enabled"))) {
            return;
        }
        Block point = getRegistrationPoint(block, type);
        if (point == null) {
            return;
        }
        if (straw && !plugin.getStrawBeds().canProtect(point.getWorld())) {
            player.sendMessage(ChatColor.RED + plugin.message("straw-bed-protection-unavailable",
                    "Could not register this Straw Bed. Wake protection is unavailable on this server."));
            return;
        }
        RegistrationStatus status;
        try {
            if (!anchor && plugin.getServer().getPluginManager().isPluginEnabled("WorldGuard")
                    && WorldGuardSleep.denied(player, point)) {
                player.sendMessage(ChatColor.RED + plugin.message("bed-sleep-denied-message",
                        "You can't claim this bed because sleeping is disabled here."));
                return;
            }
            status = plugin.getPlayerBedStore().registerRespawnPoint(player, point, type);
        } catch (SQLException | RuntimeException | LinkageError exception) {
            plugin.getLogger().log(Level.WARNING, "Could not register a respawn point for " + player.getUniqueId(),
                    exception);
            player.sendMessage(ChatColor.RED + plugin.message("respawn-point-registration-unavailable",
                    "Could not register this respawn point. Please try again later."));
            return;
        }

        switch (status) {
            case REGISTERED -> {
                String message = plugin.registrationSuccessMessage(type);
                player.sendMessage(anchor ? ChatColor.YELLOW + message : message);
            }
            case ALREADY_OWNED -> {
            }
            case LEGACY_PENDING -> sendLegacyImportFailure(player);
            case AT_LIMIT -> player.sendMessage(ChatColor.RED + (straw
                    ? plugin.message("max-straw-beds-message", "You have reached the maximum number of saved Straw Beds.")
                    : plugin.message("max-beds-message", "You have reached the maximum amount of saved beds.")));
            case EXCLUSIVE_OWNER -> player.sendMessage(ChatColor.RED + plugin.message(
                    anchor ? "anchor-already-has-owner" : "bed-already-has-owner",
                    anchor ? "This respawn anchor already belongs to another player."
                            : "This bed already belongs to another player."));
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

    public static List<OfflinePlayer> getKnownPlayerTargets(UUID sourceId, String pointId) throws SQLException {
        Set<UUID> existingOwners = plugin.getPlayerBedStore().getOwners(pointId);
        Map<UUID, OfflinePlayer> knownPlayers = new HashMap<>();
        var server = plugin.getServer();
        server.getOnlinePlayers().forEach(player -> knownPlayers.put(player.getUniqueId(), player));
        for (OfflinePlayer player : server.getOfflinePlayers()) {
            if (player != null) {
                knownPlayers.put(player.getUniqueId(), player);
            }
        }

        record Target(OfflinePlayer player, boolean online, String name, UUID id) {}
        return knownPlayers.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(sourceId) && !existingOwners.contains(entry.getKey()))
                .map(entry -> new Target(entry.getValue(), isOnlinePlayer(entry.getValue()),
                        getOfflinePlayerName(entry.getValue()), entry.getKey()))
                .sorted(Comparator.comparing((Target target) -> !target.online())
                        .thenComparing(Target::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(target -> target.id().toString()))
                .map(Target::player)
                .toList();
    }

    public static boolean isOnlinePlayer(OfflinePlayer player) {
        return player != null && player.isOnline();
    }

    public static boolean isKnownPlayer(OfflinePlayer player) {
        Player online = player.getPlayer();
        return (online != null && online.isOnline() && online.isConnected()) || player.hasPlayedBefore();
    }

}
