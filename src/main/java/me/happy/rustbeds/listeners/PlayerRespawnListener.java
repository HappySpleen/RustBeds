package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.PluginKeys;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.World.Environment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerRespawnEvent.RespawnReason;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.helpers.DimensionFinder;

import java.util.IdentityHashMap;
import java.util.Map;

import static me.happy.rustbeds.listeners.RespawnMenuHandler.beginRespawnMenu;
import static me.happy.rustbeds.listeners.RespawnMenuHandler.discardRespawnSession;

public class PlayerRespawnListener implements Listener {
    private final RustBeds plugin;
    private final Map<PlayerRespawnEvent, Location> vanillaBedSpawns = new IdentityHashMap<>();

    public PlayerRespawnListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        AuditLog.logPlayerDeath(player, player.getLocation());
        discardRespawnSession(player);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void captureVanillaBedSpawn(PlayerRespawnEvent event) {
        if (event.getRespawnReason() == RespawnReason.DEATH && event.isBedSpawn()) {
            vanillaBedSpawns.put(event, event.getRespawnLocation());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerRespawn(PlayerRespawnEvent e) {
        Player player = e.getPlayer();
        Location vanillaBedSpawn = vanillaBedSpawns.remove(e);
        discardRespawnSession(player);
        if (e.getRespawnReason() == RespawnReason.PLUGIN) {
            return;
        }
        player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());

        Location incoming = e.getRespawnLocation();
        Location defaultRespawn = incoming;
        if (incoming.equals(vanillaBedSpawn) && plugin.getBedrockMenus().isBedrockPlayer(player)) {
            defaultRespawn = resolveBedrockDefaultSpawn(player.getWorld());
        }
        World world = defaultRespawn.getWorld();
        if (!managesRespawnIn(plugin, world)) {
            return;
        }

        Location deathLocation = e.getRespawnReason() == RespawnReason.DEATH ? player.getLastDeathLocation() : null;
        boolean skyRequested = plugin.getConfig().getBoolean("spawn-on-sky")
                && world.getEnvironment() == Environment.NORMAL;
        Location destination = beginRespawnMenu(player, defaultRespawn,
                plugin.getConfig().getLong("respawn-menu-open-delay-ticks"), skyRequested, deathLocation,
                e.getRespawnReason() == RespawnReason.END_PORTAL);
        if (!destination.equals(incoming)) {
            e.setRespawnLocation(destination);
        }
    }

    static boolean managesRespawnIn(RustBeds plugin, World world) {
        return world != null && plugin.isWorldEnabled(world.getName())
                && world.getEnvironment() != Environment.THE_END
                && (world.getEnvironment() != Environment.NETHER
                        || plugin.getConfig().getBoolean("respawn-anchors-enabled"));
    }

    private Location resolveBedrockDefaultSpawn(World deathWorld) {
        if (Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core")) {
            try {
                Location managedSpawn = MultiverseSpawn.resolve(deathWorld);
                if (managedSpawn != null && managedSpawn.isWorldLoaded()) {
                    return managedSpawn;
                }
            } catch (LinkageError | RuntimeException exception) {
                plugin.getLogger().warning("Could not resolve the Multiverse respawn destination: " + exception);
            }
        }
        return plugin.getServer().getRespawnWorld().getSpawnLocation();
    }

    // Multiverse can retain the old bed spawn when bed-respawn is enabled. Resolve its ground spawn in that case.
    private static final class MultiverseSpawn {
        private static Location resolve(World deathWorld) {
            if (!MultiverseCoreApi.isLoaded()) {
                return null;
            }
            var api = MultiverseCoreApi.get();
            var worlds = api.getWorldManager();
            var source = worlds.getLoadedWorld(deathWorld).getOrNull();
            if (source == null) {
                return null;
            }
            if (!source.getRespawnWorldName().isEmpty()) {
                return worlds.getLoadedWorld(source.getRespawnWorldName()).map(world -> world.getSpawnLocation())
                        .getOrNull();
            }
            var config = api.getCoreConfig();
            if (config.getDefaultRespawnInOverworld()) {
                var dimensions = api.getServiceLocator().getActiveService(DimensionFinder.class);
                if (!dimensions.isOverworld(source)) {
                    return dimensions.getOverworldWorld(source).flatMap(worlds::getLoadedWorld)
                            .map(world -> world.getSpawnLocation()).getOrNull();
                }
            }
            return config.getDefaultRespawnWithinSameWorld() ? source.getSpawnLocation() : null;
        }
    }
}
