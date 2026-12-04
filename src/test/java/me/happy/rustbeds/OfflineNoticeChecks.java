package me.happy.rustbeds;

import me.happy.rustbeds.listeners.PlayerJoinListener;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.PlayerBedStore.PendingMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Uses Paper's scheduler and the real SQLite queue with simulated player connections. */
final class OfflineNoticeChecks {
    private static final String DELAY = "offline-respawn-point-destroyed-message-delay-ticks";

    private final JavaPlugin probe;
    private final RustBeds plugin;
    private final World world;
    private final Consumer<Throwable> finish;
    private final PlayerJoinListener listener;
    private final PlayerBedStore store;
    private final Object originalDelay;
    private final Client quickQuit = new Client(UUID.randomUUID());
    private final Client oldConnection = new Client(UUID.randomUUID());
    private final Client newConnection = new Client(oldConnection.id);

    private OfflineNoticeChecks(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        this.probe = probe;
        this.plugin = plugin;
        this.world = world;
        this.finish = finish;
        this.listener = new PlayerJoinListener(plugin);
        this.store = plugin.getPlayerBedStore();
        this.originalDelay = plugin.getConfig().get(DELAY);
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        var checks = new OfflineNoticeChecks(probe, plugin, world, finish);
        checks.after(1L, checks::startDelayedJoins);
    }

    private void startDelayedJoins() {
        plugin.getConfig().set(DELAY, 20L);
        enqueue(quickQuit.id, "Quick quit");
        enqueue(oldConnection.id, "Before join");
        quickQuit.join();
        oldConnection.join();
        require(quickQuit.messages.isEmpty() && oldConnection.messages.isEmpty(), "join waits for delivery delay");
        require(store.readPendingMessages(quickQuit.id).size() == 1, "joining leaves the queue intact");
        after(8L, this::disconnectAndRelog);
    }

    private void disconnectAndRelog() {
        quickQuit.connected = false;
        quickQuit.online = false;
        // The old Player still reports this UUID online after the replacement joins.
        oldConnection.connected = false;
        newConnection.join();
        enqueue(newConnection.id, "During delay");
        after(15L, this::checkOldDeadlines);
    }

    private void checkOldDeadlines() {
        require(quickQuit.messages.isEmpty() && store.readPendingMessages(quickQuit.id).size() == 1,
                "a quick quit keeps the notice queued");
        require(oldConnection.messages.isEmpty() && newConnection.messages.isEmpty(),
                "the old deadline cannot send to either connection");
        require(store.readPendingMessages(newConnection.id).size() == 2, "the relog still owns both queued notices");
        after(8L, this::checkNewDeadline);
    }

    private void checkNewDeadline() throws Exception {
        require(newConnection.messages.equals(List.of("Before join", "During delay")),
                "the new deadline reads and sends notices in queue order");
        require(store.readPendingMessages(newConnection.id).isEmpty(), "sent notices were acknowledged");
        plugin.getConfig().set(DELAY, 0L);
        checkDisconnectDuringSend();
        checkFailedAcknowledgment();
        plugin.getConfig().set(DELAY, originalDelay);
        probe.getLogger().info("OFFLINE_NOTICE_PROBE_PASSED");
        finish.accept(null);
    }

    private void checkDisconnectDuringSend() {
        var client = new Client(quickQuit.id);
        enqueue(client.id, "Disconnect during send");
        enqueue(client.id, "Unsent");
        client.onSend = message -> {
            if (message.equals("Disconnect during send")) {
                client.connected = false;
                enqueue(client.id, "Queued after read");
            }
        };
        client.join();
        require(client.messages.equals(List.of("Quick quit", "Disconnect during send")),
                "the original quick-quit notice is delivered and the disconnected send stops the batch");
        require(store.readPendingMessages(client.id).stream().map(PendingMessage::message).toList()
                        .equals(List.of("Disconnect during send", "Unsent", "Queued after read")),
                "only the confirmed send is acknowledged");
    }

    private void checkFailedAcknowledgment() throws Exception {
        var client = new Client(UUID.randomUUID());
        enqueue(client.id, "Duplicate text");
        enqueue(client.id, "Duplicate text");
        List<PendingMessage> pending = store.readPendingMessages(client.id);
        require(pending.size() == 2 && pending.get(0).id() < pending.get(1).id(),
                "identical notices have distinct, ordered IDs");
        require(pending.equals(store.readPendingMessages(client.id)), "repeated reads preserve row IDs");
        var database = plugin.getDataFolder().toPath().resolve("respawn-points.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var statement = db.createStatement()) {
            statement.executeUpdate("CREATE TRIGGER fail_notice_ack BEFORE DELETE ON pending_messages "
                    + "WHEN OLD.id = " + pending.get(1).id()
                    + " BEGIN SELECT RAISE(ABORT, 'injected notice acknowledgment failure'); END");
            try {
                client.join();
                require(client.messages.equals(List.of("Duplicate text", "Duplicate text")),
                        "the zero-delay join sends before attempting acknowledgment");
                require(store.readPendingMessages(client.id).equals(pending),
                        "a failed acknowledgment rolls back the entire deletion and keeps both IDs");
            } finally {
                statement.executeUpdate("DROP TRIGGER fail_notice_ack");
            }
        }
        client.connected = false;
        var retry = new Client(client.id);
        retry.join();
        require(retry.messages.equals(client.messages), "the next login retries unacknowledged sends");
        require(store.readPendingMessages(client.id).isEmpty(), "successful retry clears the selected IDs");
        require(!store.readPendingMessages(quickQuit.id).isEmpty(), "another player's queue is preserved");
    }

    private void enqueue(UUID id, String message) {
        require(store.queuePendingMessage(id, message), "queued " + message);
    }

    private void after(long ticks, Check check) {
        Bukkit.getScheduler().runTaskLater(probe, () -> {
            try {
                check.run();
            } catch (Exception | AssertionError | LinkageError failure) {
                finish.accept(failure);
            }
        }, ticks);
    }

    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    private final class Client {
        private final UUID id;
        private final List<String> messages = new ArrayList<>();
        private boolean online = true;
        private boolean connected = true;
        private Consumer<String> onSend = message -> {};

        private Client(UUID id) {
            this.id = id;
        }

        private void join() {
            var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
            var player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                    (ignored, method, args) -> switch (method.getName()) {
                        case "getUniqueId" -> id;
                        case "getPersistentDataContainer" -> data;
                        case "isOnline" -> online;
                        case "isConnected" -> connected;
                        case "sendMessage" -> {
                            String message = (String) args[0];
                            messages.add(message);
                            onSend.accept(message);
                            yield null;
                        }
                        default -> throw new UnsupportedOperationException(method.getName());
                    });
            listener.onPlayerJoinEvent(new PlayerJoinEvent(player, (Component) null));
        }
    }
}
