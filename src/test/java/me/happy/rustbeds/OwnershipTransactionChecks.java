package me.happy.rustbeds;

import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.models.ShareInvite;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipStatus;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class OwnershipTransactionChecks {
    private final RustBeds plugin;
    private final PlayerBedStore store;
    private final Connection db;
    private final World world;

    private OwnershipTransactionChecks(RustBeds plugin, Connection db, World world) {
        this.plugin = plugin;
        this.store = plugin.getPlayerBedStore();
        this.db = db;
        this.world = world;
    }

    static void run(RustBeds plugin, World world) throws Exception {
        plugin.getConfig().set("audit-log.enabled", true);
        plugin.getConfig().set("audit-log.include-uuids", true);
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:"
                + plugin.getDataFolder().toPath().resolve("respawn-points.db"))) {
            var checks = new OwnershipTransactionChecks(plugin, db, world);
            checks.playerTransferRollsBackAndRetries();
            checks.adminGrantRollsBackAndRetries();
            checks.removalRollsBackAndRetries(RegistrationQuotaProbe.placeBed(world, 24), "bed_blocks");
            checks.removalRollsBackAndRetries(RegistrationQuotaProbe.placeAnchor(world, 28), "respawn_anchors");
            checks.ownerReadsDistinguishErrors();
            checks.failedSaveReportsFailure();
        }
    }

    private void playerTransferRollsBackAndRetries() throws Exception {
        Block bed = RegistrationQuotaProbe.placeBed(world, 16);
        String uuid = registerPhysical(bed);
        UUID source = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID otherOwner = UUID.randomUUID();
        UUID otherTarget = UUID.randomUUID();
        String fallback = UUID.randomUUID().toString();
        String recipientPrimary = UUID.randomUUID().toString();
        seed(source, bed, uuid, fallback);
        seed(recipient, bed, recipientPrimary);
        seed(otherOwner, bed, uuid);
        ShareInvite accepted = invite(source, recipient, uuid, true);
        ShareInvite superseded = invite(source, otherTarget, uuid, true);
        ShareInvite unaffected = invite(otherOwner, otherTarget, uuid, false);
        ShareInvite expired = createInvite(otherOwner, recipient, uuid, false, System.currentTimeMillis() - 1);
        require(store.acceptShareInvite(accepted, otherTarget, "Sender").status() == OwnershipStatus.INVITE_UNAVAILABLE,
                "a different recipient cannot accept a saved invitation");
        require(store.acceptShareInvite(expired, recipient, "Sender").status() == OwnershipStatus.INVITE_UNAVAILABLE,
                "an expired invitation cannot change ownership");
        ShareInvite staleSource = invite(UUID.randomUUID(), recipient, uuid, false);
        require(store.acceptShareInvite(staleSource, recipient, "Sender").status() == OwnershipStatus.SOURCE_MISSING,
                "store revalidates source ownership before adding recipient");
        Method accept = privateMethod(RespawnMenuHandler.class, "applyShareInvite", Player.class, ShareInvite.class);
        List<String> messages = new ArrayList<>();
        Player receiver = actor(recipient, messages);
        String[] writes = {
                "INSERT ON player_beds WHEN NEW.player_uuid = '" + recipient + "'",
                "DELETE ON player_beds WHEN OLD.player_uuid = '" + source + "'",
                "DELETE ON pending_share_invites WHEN OLD.invite_uuid = '" + accepted.inviteId() + "'"
        };
        for (String write : writes) {
            withFailedWrite(write, () -> {
                require(!(boolean) accept.invoke(null, receiver, accepted), "failed transfer reports failure");
                require(lastMessage(messages).startsWith(ChatColor.RED.toString()), "receiver sees only failure");
                requireOwners(uuid, source, otherOwner);
                requireList(source, uuid, fallback);
                requireList(recipient, recipientPrimary);
                require(store.readOwnedPoint(source, uuid).isPrimary(), "source primary was rolled back");
                require(store.getShareInvite(accepted.inviteId()) != null, "accepted invite remains retryable");
                require(store.getShareInvite(superseded.inviteId()) != null, "outgoing invite survives rollback");
                require(store.consumePendingMessages(source).isEmpty(), "failed transfer sent no offline success notice");
                require(!auditContains(uuid), "failed transfer emitted no success audit entry");
            });
        }

        require((boolean) accept.invoke(null, receiver, accepted), "same invitation succeeds on retry");
        requireOwners(uuid, recipient, otherOwner);
        requireList(source, fallback);
        requireList(recipient, uuid, recipientPrimary);
        require(store.readOwnedPoint(source, fallback).isPrimary(), "source fallback becomes primary");
        require(store.readOwnedPoint(recipient, recipientPrimary).isPrimary(), "recipient primary is preserved");
        require("Sender".equals(store.readOwnedPoint(recipient, uuid).getSharedByName()), "transfer metadata is retained");
        require(store.getShareInvite(accepted.inviteId()) == null, "accepted invitation is consumed");
        require(store.getShareInvite(superseded.inviteId()) == null, "former owner's other invitation is consumed");
        require(store.getShareInvite(unaffected.inviteId()) != null, "another owner's invitation remains valid");
        require(store.consumePendingMessages(source).size() == 1, "committed transfer sends one offline notice");
        require(auditContains(uuid), "committed transfer emitted a success audit entry");
        require(!(boolean) accept.invoke(null, receiver, accepted), "applied invitation cannot be replayed");
    }

    private void adminGrantRollsBackAndRetries() throws Exception {
        Block anchor = RegistrationQuotaProbe.placeAnchor(world, 20);
        String uuid = registerPhysical(anchor);
        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        UUID otherTarget = UUID.randomUUID();
        seed(owner, anchor, uuid);
        ShareInvite fulfilled = invite(owner, target, uuid, true);
        ShareInvite other = invite(owner, otherTarget, uuid, true);
        OfflinePlayer ownerPlayer = Bukkit.getOfflinePlayer(owner);
        OfflinePlayer targetPlayer = Bukkit.getOfflinePlayer(target);
        List<String> messages = new ArrayList<>();
        Player admin = actor(UUID.randomUUID(), messages);
        Method grant = privateMethod(AdminBedsMenuHandler.class, "grantRespawnPointToPlayer",
                Player.class, OfflinePlayer.class, OfflinePlayer.class, String.class);
        plugin.getConfig().set("exclusive-bed", true);

        withFailedWrite("DELETE ON pending_share_invites", () -> {
            require(!(boolean) grant.invoke(null, admin, targetPlayer, ownerPlayer, uuid), "failed grant reports failure");
            requireOwners(uuid, owner);
            requireList(owner, uuid);
            requireList(target);
            require(store.getShareInvite(fulfilled.inviteId()) != null, "fulfilled invite survives failed grant");
            require(store.getShareInvite(other.inviteId()) != null, "other invite survives failed grant");
            require(store.consumePendingMessages(target).isEmpty(), "failed grant sent no offline success notice");
            require(lastMessage(messages).startsWith(ChatColor.RED.toString()), "admin sees only failure");
            require(!auditContains(uuid), "failed grant emitted no success audit entry");
        });

        require((boolean) grant.invoke(null, admin, targetPlayer, ownerPlayer, uuid), "admin transfer succeeds on retry");
        requireOwners(uuid, target);
        require(store.getShareInvite(fulfilled.inviteId()) == null, "grant consumes the fulfilled invitation");
        require(store.getShareInvite(other.inviteId()) == null, "grant consumes the former owner's remaining invitation");
        require(store.consumePendingMessages(target).size() == 1, "committed grant sends one offline notice");
        require(auditContains(uuid), "committed grant emitted a success audit entry");

        plugin.getConfig().set("exclusive-bed", false);
        ShareInvite copied = invite(target, otherTarget, uuid, false);
        ShareInvite stillValid = invite(target, owner, uuid, false);
        require((boolean) grant.invoke(null, admin, Bukkit.getOfflinePlayer(otherTarget), targetPlayer, uuid),
                "nonexclusive grant copies instead of transferring");
        requireOwners(uuid, target, otherTarget);
        require(store.getShareInvite(copied.inviteId()) == null, "copy consumes fulfilled invitation");
        require(store.getShareInvite(stillValid.inviteId()) != null, "copy retains invitation for a different recipient");
        require(store.acceptShareInvite(stillValid, owner, "Sender").status() == OwnershipStatus.COMMITTED,
                "nonexclusive share leaves the sender's point intact");
        requireOwners(uuid, target, otherTarget, owner);
    }

    private void removalRollsBackAndRetries(Block block, String registry) throws Exception {
        String uuid = registerPhysical(block);
        UUID first = UUID.randomUUID();
        UUID last = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        seed(first, block, uuid);
        seed(last, block, uuid);
        ShareInvite pending = invite(last, recipient, uuid, true);
        require(BedsUtils.removePlayerBed(uuid, Bukkit.getOfflinePlayer(recipient)) == null,
                "removing a nonexistent ownership is a no-op");
        require(BedsUtils.removePlayerBed(uuid, Bukkit.getOfflinePlayer(first)) != null, "nonlast removal commits");
        require(uuid.equals(BedsUtils.getRespawnPointUuid(block)), "remaining owner keeps the physical identity");

        withFailedWrite("DELETE ON player_beds", () -> {
            expectSqlFailure(() -> BedsUtils.removePlayerBed(uuid, Bukkit.getOfflinePlayer(last)));
            requireOwners(uuid, last);
            require(uuid.equals(BedsUtils.getRespawnPointUuid(block)), "failed owner delete keeps physical UUID");
            require(store.getShareInvite(pending.inviteId()) != null, "failed owner delete keeps invitation");
        });
        withFailedWrite("DELETE ON " + registry, () -> {
            expectSqlFailure(() -> BedsUtils.removePlayerBed(uuid, Bukkit.getOfflinePlayer(last)));
            requireOwners(uuid, last);
            require(uuid.equals(BedsUtils.getRespawnPointUuid(block)), "failed registry delete keeps physical UUID");
            require(store.getShareInvite(pending.inviteId()) != null, "failed registry delete restores invitation");
        });
        require(BedsUtils.removePlayerBed(uuid, Bukkit.getOfflinePlayer(last)) != null, "last-owner removal succeeds on retry");
        requireOwners(uuid);
        require(BedsUtils.getRespawnPointUuid(block) == null, "last-owner removal clears physical UUID");
        require(store.getShareInvite(pending.inviteId()) == null, "last-owner removal consumes obsolete invitation");
    }

    private void ownerReadsDistinguishErrors() throws Exception {
        String uuid = UUID.randomUUID().toString();
        require(!store.hasAnyKnownOwner(uuid) && store.getOwners(uuid).isEmpty(), "confirmed absence is empty");
        execute("ALTER TABLE player_beds RENAME TO unavailable_player_beds");
        try {
            expectSqlFailure(() -> store.hasAnyKnownOwner(uuid));
            expectSqlFailure(() -> store.hasOwnerOtherThan(uuid, UUID.randomUUID()));
            expectSqlFailure(() -> store.getOwners(uuid));
        } finally {
            execute("ALTER TABLE unavailable_player_beds RENAME TO player_beds");
        }
        require(!store.hasAnyKnownOwner(uuid), "owner reads recover after a database error");
    }

    private void failedSaveReportsFailure() throws Exception {
        Block bed = RegistrationQuotaProbe.placeBed(world, 32);
        UUID owner = UUID.randomUUID();
        String original = UUID.randomUUID().toString();
        String replacement = UUID.randomUUID().toString();
        seed(owner, bed, original);
        var data = store.loadPlayerBeds(owner);
        BedData point = data.getPlayerBedData().remove(original);
        data.getPlayerBedData().put(replacement, point);
        withFailedWrite("INSERT ON player_beds", () -> {
            require(!store.savePlayerBeds(owner, data), "failed save reports an uncommitted change");
            requireList(owner, original);
        });
        require(store.savePlayerBeds(owner, data), "saved list commits on retry");
        requireList(owner, replacement);
    }

    private String registerPhysical(Block block) throws SQLException {
        String uuid = UUID.randomUUID().toString();
        if (block.getType() == Material.RESPAWN_ANCHOR) {
            try (var statement = db.prepareStatement(
                    "INSERT INTO respawn_anchors (anchor_uuid, location_key) VALUES (?, ?)")) {
                statement.setString(1, uuid);
                statement.setString(2, world.getName() + ";" + block.getX() + ";" + block.getY() + ";" + block.getZ());
                statement.executeUpdate();
            }
        } else {
            plugin.getBedBlockStore().bind(world.key(), block.getX(), block.getY(), block.getZ(), uuid);
        }
        return uuid;
    }

    private void seed(UUID owner, Block block, String... uuids) {
        var points = new PlayerBedsData();
        Material material = block.getType();
        var type = material == Material.RESPAWN_ANCHOR ? BedData.RespawnPointType.ANCHOR : BedData.RespawnPointType.BED;
        String coords = block.getX() + ":" + block.getY() + ":" + block.getZ();
        for (String uuid : uuids) {
            points.getPlayerBedData().put(uuid, new BedData(type, "Saved point", material, coords, coords,
                    world.getName(), 42L, uuid.equals(uuids[0])));
        }
        require(store.savePlayerBeds(owner, points), "fixture ownership committed");
    }

    private ShareInvite invite(UUID sender, UUID recipient, String uuid, boolean transfer) {
        return createInvite(sender, recipient, uuid, transfer, System.currentTimeMillis() + 60_000L);
    }

    private ShareInvite createInvite(UUID sender, UUID recipient, String uuid, boolean transfer, long expiry) {
        ShareInvite invite = store.createShareInvite(sender, "Sender", recipient, "Target", uuid, transfer, expiry);
        require(invite != null, "fixture invitation committed");
        return invite;
    }

    private void requireOwners(String uuid, UUID... owners) throws SQLException {
        require(store.getOwners(uuid).equals(Set.of(owners)), "owner set matches expected state");
    }

    private void requireList(UUID player, String... uuids) {
        var points = store.loadPlayerBeds(player);
        Set<String> actual = points == null ? Set.of() : points.getPlayerBedData().keySet();
        require(actual.equals(Set.of(uuids)), "player's complete ownership list matches expected state");
    }

    private boolean auditContains(String uuid) throws Exception {
        Path directory = plugin.getDataFolder().toPath().resolve("Logs");
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (var files = Files.list(directory)) {
            for (Path path : files.toList()) {
                if (Files.readString(path).contains(uuid)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Player actor(UUID uuid, List<String> messages) {
        return (Player) Proxy.newProxyInstance(OwnershipTransactionChecks.class.getClassLoader(),
                new Class<?>[] {Player.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> "OwnershipProbe";
                    case "getPlayer" -> proxy;
                    case "sendMessage" -> {
                        messages.add(String.valueOf(args[0]));
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private static Method privateMethod(Class<?> type, String name, Class<?>... signature) throws Exception {
        Method method = type.getDeclaredMethod(name, signature);
        method.setAccessible(true);
        return method;
    }

    private static String lastMessage(List<String> messages) {
        require(!messages.isEmpty(), "an operation reported a result");
        return messages.getLast();
    }

    private void withFailedWrite(String event, CheckedAction action) throws Exception {
        execute("CREATE TRIGGER simulate_failure BEFORE " + event
                + " BEGIN SELECT RAISE(ABORT, 'injected write failure'); END");
        try {
            action.run();
        } finally {
            execute("DROP TRIGGER simulate_failure");
        }
    }

    private void execute(String sql) throws SQLException {
        try (var statement = db.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static void expectSqlFailure(CheckedAction action) throws Exception {
        try {
            action.run();
        } catch (SQLException expected) {
            return;
        }
        throw new AssertionError("Database failure was reported as a valid result");
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}
