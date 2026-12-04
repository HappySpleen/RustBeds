package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public class RespawnAnchorListener implements Listener {
    private static final Map<UUID, PendingAnchorSelection> PENDING_SELECTIONS = new HashMap<>();

    private final RustBeds plugin;

    public RespawnAnchorListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }

        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        PENDING_SELECTIONS.remove(playerId);
        Block clickedBlock = event.getClickedBlock();
        if (event.getHand() == null || event.useInteractedBlock() == Event.Result.DENY
                || !plugin.getConfig().getBoolean("respawn-anchors-enabled")
                || clickedBlock == null || clickedBlock.getWorld() != player.getWorld()
                || !plugin.isWorldEnabled(clickedBlock.getWorld().getName())
                || !(clickedBlock.getBlockData() instanceof RespawnAnchor anchor) || anchor.getCharges() == 0) {
            return;
        }

        PendingAnchorSelection pending = new PendingAnchorSelection(event, clickedBlock, anchor.getCharges(),
                Bukkit.getCurrentTick());
        PENDING_SELECTIONS.put(playerId, pending);
        // Paper dispatches the spawn event during block use, in the same tick as this click.
        Bukkit.getScheduler().runTask(plugin, () -> PENDING_SELECTIONS.remove(playerId, pending));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAnchorBreak(BlockBreakEvent event) {
        if (event.getBlock().getType() == Material.RESPAWN_ANCHOR) {
            discardSelectionAt(event.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAnchorPlace(BlockPlaceEvent event) {
        if (event.canBuild() && event.getBlockPlaced().getType() == Material.RESPAWN_ANCHOR) {
            discardSelectionAt(event.getBlockPlaced());
        }
    }

    private void discardSelectionAt(Block block) {
        PENDING_SELECTIONS.values().removeIf(pending -> pending.block().equals(block));
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        PENDING_SELECTIONS.remove(event.getPlayer().getUniqueId());
    }

    static Block consumePendingAnchor(Player player, Location respawnLocation) {
        PendingAnchorSelection pending = PENDING_SELECTIONS.remove(player.getUniqueId());
        if (pending == null || pending.interaction().getPlayer() != player || pending.tick() != Bukkit.getCurrentTick()
                || pending.interaction().useInteractedBlock() == Event.Result.DENY || respawnLocation == null) {
            return null;
        }

        Block block = pending.block();
        if (!respawnLocation.isWorldLoaded() || respawnLocation.getWorld() != block.getWorld()
                || player.getWorld() != block.getWorld() || respawnLocation.getBlockX() != block.getX()
                || respawnLocation.getBlockY() != block.getY() || respawnLocation.getBlockZ() != block.getZ()) {
            return null;
        }

        return block.getBlockData() instanceof RespawnAnchor anchor && anchor.getCharges() == pending.charges()
                ? block : null;
    }

    private record PendingAnchorSelection(PlayerInteractEvent interaction, Block block, int charges, int tick) {
    }
}
