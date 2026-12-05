package me.happy.rustbeds.listeners;

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.PlayerUtils;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerSpawnChangeEvent;

public class PlayerSetSpawnListener implements Listener {

    private final RustBeds plugin;

    public PlayerSetSpawnListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerSpawnChange(PlayerSpawnChangeEvent event) {
        // Paper dispatches the legacy event before PlayerSetSpawnEvent and copies its cancellation.
        // Cancelling only the supported event would expose a live BED proposal to legacy listeners
        // that ignore cancelled events. Bed-enter protection and registration run separately.
        if (event.getCause() == PlayerSpawnChangeEvent.Cause.BED
                && plugin.isWorldEnabled(event.getPlayer().getWorld().getName())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerSetBedSpawn(PlayerSetSpawnEvent event) {
        if (event.getCause() == PlayerSetSpawnEvent.Cause.BED
                && plugin.isWorldEnabled(event.getPlayer().getWorld().getName())) {
            event.setNotifyPlayer(false);
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerSetAnchorSpawn(PlayerSetSpawnEvent event) {
        if (event.getCause() != PlayerSetSpawnEvent.Cause.RESPAWN_ANCHOR) {
            return;
        }

        Location location = event.getLocation();
        Block anchor = RespawnAnchorListener.consumePendingAnchor(event.getPlayer(), location);
        if (anchor == null || event.isCancelled() || !plugin.getConfig().getBoolean("respawn-anchors-enabled")
                || !plugin.isWorldEnabled(anchor.getWorld().getName())) {
            return;
        }

        // Suppress the vanilla spawn only after the exact interaction and final protection result are known.
        event.setNotifyPlayer(false);
        event.setCancelled(true);
        PlayerUtils.registerRespawnPoint(event.getPlayer(), anchor, BedData.RespawnPointType.ANCHOR);
    }
}
