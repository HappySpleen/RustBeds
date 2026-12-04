package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.destination.core.ExactDestination;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

import static java.util.concurrent.CompletableFuture.completedFuture;

public final class TeleportUtils {
    private static boolean warnedInvalidProvider;
    private static boolean warnedMissingMultiverse;

    private TeleportUtils() {
    }

    // Start on the server thread. The result is also delivered on that thread.
    public static CompletableFuture<Boolean> teleport(Player player, Location location) {
        if (player == null || !player.isOnline() || location == null || !location.isWorldLoaded()) {
            return completedFuture(false);
        }

        String provider = getPlugin().getConfig().getString("teleport-provider", "vanilla");
        if (provider == null) {
            return teleportVanilla(player, location);
        }

        String normalizedProvider = provider.trim().toLowerCase(Locale.ROOT);
        if (normalizedProvider.isEmpty() || normalizedProvider.equals("vanilla")) {
            return teleportVanilla(player, location);
        }

        if (normalizedProvider.equals("multiverse")) {
            return teleportMultiverse(player, location);
        }

        if (!warnedInvalidProvider) {
            getPlugin().getLogger().warning("Unknown teleport-provider '" + provider
                    + "'. Falling back to vanilla teleporting.");
            warnedInvalidProvider = true;
        }
        return teleportVanilla(player, location);
    }

    private static CompletableFuture<Boolean> teleportVanilla(Player player, Location location) {
        try {
            return completedFuture(player.teleport(location));
        } catch (RuntimeException exception) {
            return failedTeleport(player, exception);
        }
    }

    private static CompletableFuture<Boolean> teleportMultiverse(Player player, Location location) {
        if (Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core")) {
            try {
                CompletableFuture<Boolean> result = MultiverseTeleport.start(player, location);
                if (result != null) {
                    return result;
                }
            } catch (LinkageError exception) {
                // Older Multiverse versions may not supply the typed API.
                if (!warnedMissingMultiverse) {
                    getPlugin().getLogger().log(Level.WARNING, "Could not link the Multiverse teleport API.", exception);
                }
            } catch (RuntimeException exception) {
                return failedTeleport(player, exception);
            }
        }
        if (!warnedMissingMultiverse) {
            getPlugin().getLogger().warning("Multiverse teleport API is unavailable. Falling back to vanilla teleporting.");
            warnedMissingMultiverse = true;
        }
        return teleportVanilla(player, location);
    }

    private static CompletableFuture<Boolean> failedTeleport(Player player, RuntimeException exception) {
        getPlugin().getLogger().log(Level.WARNING, "Could not teleport " + player.getName(), exception);
        return completedFuture(false);
    }

    // Resolve the optional provider's classes only when Multiverse is selected and enabled.
    private static final class MultiverseTeleport {
        private static CompletableFuture<Boolean> start(Player player, Location location) {
            if (!MultiverseCoreApi.isLoaded()) {
                return null;
            }
            MultiverseCoreApi api = MultiverseCoreApi.get();
            if (!(api.getDestinationsProvider().getDestinationById("e") instanceof ExactDestination exact)) {
                return null;
            }

            CompletableFuture<Boolean> result = new CompletableFuture<>();
            // The default passenger mode produces one result for the player.
            api.getSafetyTeleporter().to(exact.fromLocation(location))
                    .by(Bukkit.getConsoleSender())
                    .teleportSingle(player)
                    .getAttempts().getFirst()
                    .onSuccess(() -> completeOnServerThread(result, true))
                    .onFailure(() -> completeOnServerThread(result, false));
            return result;
        }

        private static void completeOnServerThread(CompletableFuture<Boolean> result, boolean success) {
            if (Bukkit.isPrimaryThread()) {
                result.complete(success);
            } else if (getPlugin().isEnabled()) {
                Bukkit.getScheduler().runTask(getPlugin(), () -> result.complete(success));
            }
        }
    }

    private static RustBeds getPlugin() {
        return RustBeds.getInstance();
    }
}
