package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.PlayerBedStore.PendingMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static me.happy.rustbeds.utils.PlayerUtils.sendLegacyImportFailure;
import static me.happy.rustbeds.utils.PlayerUtils.undoPropPlayer;
import static me.happy.rustbeds.listeners.RespawnMenuHandler.recoverPendingRespawn;
import static me.happy.rustbeds.listeners.RespawnMenuHandler.sendPendingShareInviteNotifications;

public class PlayerJoinListener implements Listener {
    private final RustBeds plugin;

    public PlayerJoinListener(RustBeds plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onPlayerJoinEvent(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        undoPropPlayer(p);
        recoverPendingRespawn(p);

        if (plugin.getPlayerBedStore().importLegacyBeds(p).failed()) {
            sendLegacyImportFailure(p);
        }
        sendPendingShareInviteNotifications(p);

        long delayTicks = plugin.getOfflineRespawnPointDestroyedMessageDelayTicks();
        if (delayTicks <= 0L) {
            deliverPendingMessages(p);
            return;
        }

        Bukkit.getScheduler().runTaskLater(plugin, () -> deliverPendingMessages(p), delayTicks);
    }

    private void deliverPendingMessages(Player player) {
        // Paper checks this connection even when the same UUID has already logged back in.
        if (!player.isConnected()) {
            return;
        }

        var store = plugin.getPlayerBedStore();
        deliverPendingMessages(store, player, store.readPendingMessages(player.getUniqueId()));
    }

    static void deliverPendingMessages(PlayerBedStore store, Player player, List<PendingMessage> pendingMessages) {
        UUID playerId = player.getUniqueId();
        List<Long> sentIds = new ArrayList<>();
        try {
            for (PendingMessage message : pendingMessages) {
                if (!player.isConnected()) {
                    break;
                }
                player.sendMessage(message.message());
                if (!player.isConnected()) {
                    break;
                }
                sentIds.add(message.id());
            }
        } finally {
            store.acknowledgePendingMessages(playerId, sentIds);
        }
    }
}
