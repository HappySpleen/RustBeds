package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.PlayerUtils;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBedEnterEvent;

public class PlayerGetsOnBedListener implements Listener {

    private final RustBeds plugin;

    public PlayerGetsOnBedListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerGetOnBed(PlayerBedEnterEvent event) {
        Player player = event.getPlayer();
        if (!plugin.isWorldEnabled(event.getBed().getWorld().getName())) {
            return;
        }

        // Paper also reports a default sleep refusal (such as daytime) as cancelled.
        // A player can still set spawn then, unless a handler explicitly denies bed use.
        if (event.useBed() == Event.Result.DENY || event.enterAction().problem() != null
                || !event.enterAction().canSetSpawn().success()) {
            return;
        }

        PlayerUtils.registerRespawnPoint(player, event.getBed(), BedData.RespawnPointType.BED);
    }

}
