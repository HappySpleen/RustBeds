package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.PlayerUtils;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBedEnterEvent;

public class PlayerGetsOnBedListener implements Listener {

    RustBeds plugin;

    public PlayerGetsOnBedListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPlayerGetOnBed(PlayerBedEnterEvent e) {
        Player player = e.getPlayer();
        if (!plugin.isWorldEnabled(player.getWorld().getName())) {
            return;
        }

        if (e.enterAction().problem() != null || !e.enterAction().canSetSpawn().success()) {
            return;
        }

        PlayerUtils.registerRespawnPoint(player, e.getBed(), BedData.RespawnPointType.BED);
    }

}
