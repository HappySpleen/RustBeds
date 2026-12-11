package me.happy.rustbeds.listeners;

import io.papermc.paper.block.bed.BedRuleResult;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.PlayerUtils;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;

public class PlayerGetsOnBedListener implements Listener {

    private final RustBeds plugin;

    public PlayerGetsOnBedListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    // The destruction listener reconciles the old identity before this registration listener runs.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStrawBedPlaced(BlockPlaceEvent event) {
        if (event.canBuild() && event.getBlockPlaced().getType() == Material.STRAW_BED) {
            PlayerUtils.registerRespawnPoint(event.getPlayer(), event.getBlockPlaced(), BedData.RespawnPointType.STRAW_BED);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerGetOnBed(PlayerBedEnterEvent event) {
        Player player = event.getPlayer();
        if (!plugin.isWorldEnabled(event.getBed().getWorld().getName())) {
            return;
        }

        // Paper also reports a default sleep refusal (such as daytime) as cancelled.
        // A player can still set spawn then, unless a handler explicitly denies bed use.
        if (event.useBed() == Event.Result.DENY || event.enterAction().problem() != null) {
            return;
        }

        if (event.getBed().getType() == Material.STRAW_BED) {
            // Straw Beds permit sleep but never set a vanilla spawn. Like ordinary beds,
            // clicking during the day can register the point even though sleep is refused.
            if (event.enterAction().canSleep().success()
                    || event.enterAction().canSleep() == BedRuleResult.TOO_MUCH_LIGHT) {
                PlayerUtils.registerRespawnPoint(player, event.getBed(), BedData.RespawnPointType.STRAW_BED);
            }
        } else if (event.enterAction().canSetSpawn().success()) {
            PlayerUtils.registerRespawnPoint(player, event.getBed(), BedData.RespawnPointType.BED);
        }
    }

}
