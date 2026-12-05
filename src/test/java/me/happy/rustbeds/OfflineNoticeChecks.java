package me.happy.rustbeds;

import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.listeners.PlayerJoinListener;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.PlayerBedStore.PendingMessage;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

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
        checkMixedDestructionNotices();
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

    private void checkMixedDestructionNotices() throws Exception {
        var online = new Client(UUID.randomUUID());
        var offline = new Client(UUID.randomUUID());
        var block = RegistrationQuotaProbe.placeBed(world, 384);
        String uuid = UUID.randomUUID().toString();
        plugin.getBedBlockStore().bind(world.key(), block.getX(), block.getY(), block.getZ(), uuid);
        String coords = block.getX() + ":" + block.getY() + ":" + block.getZ();
        for (var owner : List.of(online, offline)) {
            var points = new PlayerBedsData();
            points.getPlayerBedData().put(uuid, new BedData(BedData.RespawnPointType.BED, null, Material.RED_BED,
                    coords, coords, world.getName(), 0L, true));
            require(store.savePlayerBeds(owner.id, points), "mixed destruction owner saved");
        }
        enqueue(online.id, "Earlier notice");
        List<PendingMessage> earlier = store.readPendingMessages(online.id);
        var constructor = BedDestroyedListener.class.getDeclaredConstructor(RustBeds.class, Function.class);
        constructor.setAccessible(true);
        Player active = online.player();
        Function<UUID, Player> lookup = owner -> owner.equals(online.id) ? active : null;
        var destruction = constructor.newInstance(plugin, lookup);
        var database = plugin.getDataFolder().toPath().resolve("respawn-points.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var statement = db.createStatement()) {
            statement.executeUpdate("CREATE TRIGGER fail_offline_notice BEFORE INSERT ON pending_messages "
                    + "WHEN NEW.player_uuid = '" + offline.id + "' BEGIN SELECT RAISE(ABORT, 'offline insert failed'); END");
            try {
                destruction.onBlockBreak(new BlockBreakEvent(block, active));
                block.setType(Material.AIR, false);
                require(online.messages.isEmpty() && store.readPendingMessages(online.id).equals(earlier)
                                && store.readPendingMessages(offline.id).isEmpty(),
                        "a failed offline enqueue rolls back queued notices and suppresses immediate feedback");
                require(store.getOwners(uuid).size() == 2, "both owners survive the failed queue write");
            } finally {
                statement.executeUpdate("DROP TRIGGER fail_offline_notice");
            }
        }

        online.onSend = message -> {
            try (var outside = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var statement = outside.prepareStatement("SELECT 1 FROM player_beds WHERE bed_uuid = ?")) {
                statement.setString(1, uuid);
                try (var rows = statement.executeQuery()) {
                    require(!rows.next(), "active feedback observes committed ownership removal on another connection");
                }
            } catch (java.sql.SQLException exception) {
                throw new AssertionError(exception);
            }
            require(store.readPendingMessages(offline.id).size() == 1, "offline notice committed before active feedback");
        };
        destruction.retryDestroyedPoints();
        require(online.messages.size() == 1 && online.messages.getFirst().contains("X: " + block.getX()),
                "active owner gets the localized location message after commit");
        require(BedsUtils.readRespawnPointUuid(block, false) == null && store.getOwners(uuid).isEmpty(),
                "destruction retry removes the binding and both owners");
        require(store.readPendingMessages(online.id).equals(earlier), "immediate send acknowledges only its own ID");
        List<PendingMessage> pending = store.readPendingMessages(offline.id);
        require(pending.size() == 1 && pending.getFirst().message().equals(online.messages.getFirst()),
                "the offline co-owner has a matching durable notice");
        destruction.retryDestroyedPoints();
        require(store.readPendingMessages(offline.id).equals(pending) && online.messages.size() == 1,
                "repeated cleanup does not duplicate delivery");
        offline.join();
        require(offline.messages.equals(online.messages) && store.readPendingMessages(offline.id).isEmpty(),
                "the offline destruction notice uses the existing join acknowledgement path");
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
            listener.onPlayerJoinEvent(new PlayerJoinEvent(player(), (Component) null));
        }

        private Player player() {
            var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
            return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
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
        }
    }
}
