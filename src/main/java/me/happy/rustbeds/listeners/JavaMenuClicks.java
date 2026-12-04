package me.happy.rustbeds.listeners;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.bukkit.plugin.Plugin;

import java.util.IdentityHashMap;
import java.util.Map;

final class JavaMenuClicks {
    private final Map<InventoryView, Runnable> pending = new IdentityHashMap<>();

    void queue(Plugin plugin, Player player, InventoryView view, Runnable dispatch) {
        if (player.getOpenInventory() != view || pending.putIfAbsent(view, dispatch) != null) {
            return;
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (pending.remove(view, dispatch) && player.isOnline() && player.isConnected()
                    && player.getOpenInventory() == view) {
                dispatch.run();
            }
        });
    }

    void discard(InventoryView view) {
        pending.remove(view);
    }

    record Selection(int slot, String rowId) {
    }
}
