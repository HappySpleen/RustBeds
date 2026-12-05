package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.destination.core.ExactDestination;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;

import static java.util.concurrent.CompletableFuture.completedFuture;

public final class TeleportUtils {
    private static final long RESPONSE_TIMEOUT_TICKS = 100;
    private static final Map<UUID, Attempt> IN_FLIGHT = new HashMap<>();
    private static boolean warnedInvalidProvider;
    private static boolean warnedMissingMultiverse;

    private TeleportUtils() {
    }

    public enum Outcome {
        ARRIVED, FAILED, NO_RESPONSE
    }

    /**
     * Starts at most one provider move per connection, on the server thread. NO_RESPONSE is a
     * notification only. A late terminal result still belongs to this attempt and releases the move.
     */
    public static boolean teleport(Player player, Supplier<Location> destination, Consumer<Outcome> onResult) {
        RustBeds plugin = getPlugin();
        if (!plugin.isEnabled() || !player.isConnected() || isInFlight(player)) {
            return false;
        }

        UUID playerId = player.getUniqueId();
        Attempt attempt = new Attempt(player, onResult);
        Attempt previous = IN_FLIGHT.put(playerId, attempt);
        if (previous != null) {
            previous.cancelTimeout();
        }

        CompletableFuture<Boolean> result;
        try {
            Location location = destination.get();
            result = location == null || !location.isWorldLoaded()
                    ? completedFuture(false) : startProvider(player, location);
        } catch (RuntimeException exception) {
            result = CompletableFuture.failedFuture(exception);
        }
        if (!plugin.isEnabled() || IN_FLIGHT.get(playerId) != attempt) {
            return true; // A synchronous teleport event may disconnect the player.
        }
        if (result == null || !result.isDone()) {
            attempt.timeout = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                if (IN_FLIGHT.get(playerId) == attempt && player.isConnected()) {
                    plugin.getLogger().warning("Teleport provider has not reported a result for " + player.getName());
                    attempt.deliver(Outcome.NO_RESPONSE);
                }
            }, RESPONSE_TIMEOUT_TICKS);
        }
        if (result != null) {
            result.whenComplete((arrived, exception) -> {
                Runnable finish = () -> finish(playerId, attempt, arrived, exception);
                if (plugin.isEnabled()) {
                    if (Bukkit.isPrimaryThread()) {
                        finish.run();
                    } else {
                        Bukkit.getScheduler().runTask(plugin, finish);
                    }
                }
            });
        }
        return true;
    }

    private static void finish(UUID playerId, Attempt attempt, Boolean arrived, Throwable exception) {
        if (!IN_FLIGHT.remove(playerId, attempt)) {
            return;
        }
        attempt.cancelTimeout();
        if (exception != null) {
            getPlugin().getLogger().log(Level.WARNING, "Could not teleport " + attempt.player.getName(), exception);
        }
        if (attempt.player.isConnected()) {
            attempt.deliver(Boolean.TRUE.equals(arrived) ? Outcome.ARRIVED : Outcome.FAILED);
        }
    }

    public static boolean isInFlight(Player player) {
        Attempt attempt = IN_FLIGHT.get(player.getUniqueId());
        return attempt != null && attempt.player == player;
    }

    public static void forget(Player player) {
        if (isInFlight(player)) {
            IN_FLIGHT.remove(player.getUniqueId()).cancelTimeout();
        }
    }

    public static void shutdown() {
        IN_FLIGHT.values().forEach(Attempt::cancelTimeout);
        IN_FLIGHT.clear();
    }

    private static CompletableFuture<Boolean> startProvider(Player player, Location location) {
        String provider = getPlugin().getConfig().getString("teleport-provider", "vanilla");
        String normalized = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        if (normalized.equals("multiverse")) {
            Supplier<CompletableFuture<Boolean>> move = prepareMultiverse(player, location);
            if (move != null) {
                try {
                    return move.get();
                } catch (LinkageError | RuntimeException exception) {
                    // The optional provider may already have handed off the move.
                    getPlugin().getLogger().log(Level.WARNING, "Lost the Multiverse teleport result for " + player.getName(),
                            exception);
                    return null;
                }
            }
        } else if (!normalized.isEmpty() && !normalized.equals("vanilla") && !warnedInvalidProvider) {
            getPlugin().getLogger().warning("Unknown teleport-provider '" + provider
                    + "'. Falling back to vanilla teleporting.");
            warnedInvalidProvider = true;
        }

        int chunkX = location.getBlockX() >> 4;
        int chunkZ = location.getBlockZ() >> 4;
        return location.getWorld().isChunkLoaded(chunkX, chunkZ)
                ? completedFuture(player.teleport(location)) : player.teleportAsync(location);
    }

    private static Supplier<CompletableFuture<Boolean>> prepareMultiverse(Player player, Location location) {
        if (Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core")) {
            try {
                Supplier<CompletableFuture<Boolean>> move = MultiverseTeleport.prepare(player, location);
                if (move != null) {
                    return move;
                }
            } catch (LinkageError exception) {
                if (!warnedMissingMultiverse) {
                    getPlugin().getLogger().log(Level.WARNING, "Could not link the Multiverse teleport API.", exception);
                }
            }
        }
        if (!warnedMissingMultiverse) {
            getPlugin().getLogger().warning("Multiverse teleport API is unavailable. Falling back to vanilla teleporting.");
            warnedMissingMultiverse = true;
        }
        return null;
    }

    // Resolve the optional provider's classes only when Multiverse is selected and enabled.
    private static final class MultiverseTeleport {
        private static Supplier<CompletableFuture<Boolean>> prepare(Player player, Location location) {
            if (!MultiverseCoreApi.isLoaded()) {
                return null;
            }
            MultiverseCoreApi api = MultiverseCoreApi.get();
            if (!(api.getDestinationsProvider().getDestinationById("e") instanceof ExactDestination exact)) {
                return null;
            }
            var action = api.getSafetyTeleporter().to(exact.fromLocation(location)).by(Bukkit.getConsoleSender());
            return () -> {
                CompletableFuture<Boolean> result = new CompletableFuture<>();
                action.teleportSingle(player).getAttempts().getFirst()
                        .onSuccess(() -> result.complete(true))
                        .onFailure(() -> result.complete(false));
                return result;
            };
        }
    }

    private static final class Attempt {
        private final Player player;
        private final Consumer<Outcome> onResult;
        private BukkitTask timeout;

        private Attempt(Player player, Consumer<Outcome> onResult) {
            this.player = player;
            this.onResult = onResult;
        }

        private void cancelTimeout() {
            if (timeout != null) {
                timeout.cancel();
            }
        }

        private void deliver(Outcome outcome) {
            try {
                onResult.accept(outcome);
            } catch (RuntimeException exception) {
                getPlugin().getLogger().log(Level.WARNING, "Could not apply teleport result for " + player.getName(),
                        exception);
            }
        }
    }

    private static RustBeds getPlugin() {
        return RustBeds.getInstance();
    }
}
