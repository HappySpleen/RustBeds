package me.happy.rustbeds;

import io.papermc.paper.event.server.AsyncServerDataFixerRemoveBlockEntityEvent;
import io.papermc.paper.math.Position;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.LegacyBedMigrationListener;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.models.ShareInvite;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PluginKeys;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipStatus;
import net.kyori.adventure.key.Key;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
            checks.pendingIndexesSurviveUpgrade();
            checks.playerTransferRollsBackAndRetries();
            checks.shareEligibilityChanges();
            checks.adminGrantRollsBackAndRetries();
            checks.removalRollsBackAndRetries(RegistrationQuotaProbe.placeBed(world, 24), "bed_blocks");
            checks.removalRollsBackAndRetries(RegistrationQuotaProbe.placeAnchor(world, 28), "respawn_anchors");
            checks.destructionRollsBackAndReplays(RegistrationQuotaProbe.placeBed(world, 56), false);
            checks.destructionRollsBackAndReplays(RegistrationQuotaProbe.placeAnchor(world, 60), true);
            checks.legacyBedBindingConflicts();
            checks.ownerReadsDistinguishErrors();
            checks.failedSaveReportsFailure();
        }
    }

    private void pendingIndexesSurviveUpgrade() throws Exception {
        List<String> indexes = List.of("idx_pending_messages_player_uuid", "idx_pending_share_invites_expires_at",
                "idx_pending_share_invites_bed_uuid_nocase");
        requirePendingIndexes(indexes);
        for (String index : indexes) {
            execute("DROP INDEX " + index);
        }

        UUID owner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        require(store.queuePendingMessage(owner, "Duplicate notice"), "seed first pre-upgrade notice");
        require(store.queuePendingMessage(target, "Other owner"), "seed interleaved notice");
        require(store.queuePendingMessage(owner, "Duplicate notice"), "seed second pre-upgrade notice");
        var notices = store.readPendingMessages(owner);
        var otherNotices = store.readPendingMessages(target);
        require(notices.size() == 2 && notices.getFirst().id() < otherNotices.getFirst().id()
                        && otherNotices.getFirst().id() < notices.getLast().id(),
                "pre-upgrade notices have ascending distinct row IDs");

        String point = "abcdef00-0000-4000-8000-000000000001";
        ShareInvite active = invite(owner, target, point, false);
        ShareInvite legacyCase = invite(owner, target, point.toUpperCase(Locale.ROOT), false);
        ShareInvite expired = createInvite(owner, target, UUID.randomUUID().toString(), false, 0L);

        for (int initialization = 0; initialization < 2; initialization++) {
            store.reload();
            requirePendingIndexes(indexes);
            require(store.readPendingMessages(owner).equals(notices)
                            && store.readPendingMessages(target).equals(otherNotices),
                    "initialization preserves notice IDs, duplicates, owner and order");
            require(active.equals(store.getShareInvite(active.inviteId()))
                            && legacyCase.equals(store.getShareInvite(legacyCase.inviteId())),
                    "initialization preserves both spellings of a point under existing invite uniqueness");
            require(store.getShareInvite(expired.inviteId()) == null
                            && store.getPendingShareInvites(target).size() == 2,
                    "expired invitations remain hidden after initialization");
        }

        expectSqlFailure(() -> execute("INSERT INTO pending_share_invites "
                + "SELECT '" + UUID.randomUUID() + "', sender_uuid, sender_name, target_uuid, target_name, bed_uuid, "
                + "transfer_ownership, created_at, expires_at FROM pending_share_invites WHERE invite_uuid = '"
                + active.inviteId() + "'"));
        require(store.acknowledgePendingMessages(owner, List.of(notices.getFirst().id(), otherNotices.getFirst().id()))
                        && store.readPendingMessages(owner).equals(List.of(notices.getLast()))
                        && store.readPendingMessages(target).equals(otherNotices),
                "row-ID acknowledgement removes only the selected owner's matching notice");

        invite(owner, target, UUID.randomUUID().toString(), false);
        try (var statement = db.prepareStatement("SELECT COUNT(*) FROM pending_share_invites WHERE target_uuid = ?")) {
            statement.setString(1, target.toString());
            try (var rows = statement.executeQuery()) {
                require(rows.next() && rows.getInt(1) == 3 && store.getPendingShareInvites(target).size() == 3,
                        "creating an invitation purges the expired row and keeps active invitations");
            }
        }
    }

    private void requirePendingIndexes(List<String> indexes) throws SQLException {
        try (var statement = db.prepareStatement(
                "SELECT COUNT(*) FROM sqlite_schema WHERE type = 'index' AND name IN (?, ?, ?)")) {
            for (int i = 0; i < indexes.size(); i++) {
                statement.setString(i + 1, indexes.get(i));
            }
            try (var rows = statement.executeQuery()) {
                require(rows.next() && rows.getInt(1) == indexes.size(), "initialization installs the pending queue indexes");
            }
        }
    }

    private void playerTransferRollsBackAndRetries() throws Exception {
        plugin.getConfig().set("bed-sharing", true);
        plugin.getConfig().set("exclusive-bed", true);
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
        require(store.acceptShareInvite(accepted, otherTarget, "Sender", 53).status() == OwnershipStatus.INVITE_UNAVAILABLE,
                "a different recipient cannot accept a saved invitation");
        require(store.acceptShareInvite(expired, recipient, "Sender", 53).status() == OwnershipStatus.INVITE_UNAVAILABLE,
                "an expired invitation cannot change ownership");
        ShareInvite staleSource = invite(UUID.randomUUID(), recipient, uuid, true);
        require(store.acceptShareInvite(staleSource, recipient, "Sender", 53).status() == OwnershipStatus.SOURCE_MISSING,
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
                require(store.readPendingMessages(source).isEmpty(), "failed transfer sent no offline success notice");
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
        require(store.readPendingMessages(source).size() == 1, "committed transfer sends one offline notice");
        require(auditContains(uuid), "committed transfer emitted a success audit entry");
        require(!(boolean) accept.invoke(null, receiver, accepted), "applied invitation cannot be replayed");
    }

    private void shareEligibilityChanges() throws Exception {
        var config = plugin.getConfig();
        int maxBeds = config.getInt("max-beds");
        boolean linked = config.getBoolean("link-worlds");
        Block sourceBed = RegistrationQuotaProbe.placeBed(world, 40);
        Block otherBed = RegistrationQuotaProbe.placeBed(world, 44);
        String pointId = registerPhysical(sourceBed);
        String otherPointId = registerPhysical(otherBed);
        UUID ownerId = UUID.randomUUID();
        UUID recipientId = UUID.randomUUID();
        seed(ownerId, sourceBed, pointId);
        seed(recipientId, otherBed, otherPointId);
        List<String> messages = new ArrayList<>();
        Player owner = actor(ownerId, messages);
        Player recipient = actor(recipientId, messages);
        OfflinePlayer knownRecipient = knownOfflinePlayer(recipientId);
        Method send = privateMethod(RespawnMenuHandler.class, "sendShareInvite",
                Player.class, OfflinePlayer.class, String.class, boolean.class);
        Method accept = privateMethod(RespawnMenuHandler.class, "applyShareInvite", Player.class, ShareInvite.class);

        config.set("exclusive-bed", false);
        ShareInvite request = invite(ownerId, recipientId, pointId, false);
        ShareInvite expired = createInvite(ownerId, UUID.randomUUID(), pointId, false, System.currentTimeMillis() - 1);
        require(!(boolean) accept.invoke(null, actor(expired.targetId(), messages), expired)
                        && lastMessage(messages).contains("expired"), "expired requests are rejected at acceptance");
        require(!(boolean) accept.invoke(null, owner, request), "another player cannot accept the invitation");
        require(!store.deleteShareInvite(request.inviteId(), ownerId)
                        && !store.deleteShareInvite(expired.inviteId(), expired.targetId()),
                "another player or an expired invitation cannot decline a pending request");

        config.set("bed-sharing", false);
        require(!(boolean) send.invoke(null, owner, knownRecipient, pointId, false),
                "an old recipient selection cannot send while sharing is disabled");
        require(!(boolean) accept.invoke(null, recipient, request) && lastMessage(messages).contains("disabled"),
                "sharing disabled after the invite was issued blocks acceptance");
        config.set("bed-sharing", true);
        config.set("exclusive-bed", true);
        require(!(boolean) send.invoke(null, owner, knownRecipient, pointId, false),
                "a stale copy selection cannot turn into a transfer");
        require(!(boolean) accept.invoke(null, recipient, request) && lastMessage(messages).contains("settings"),
                "an old share request cannot override the current transfer setting");

        config.set("exclusive-bed", false);
        require(!(boolean) send.invoke(null, owner, Bukkit.getOfflinePlayer(UUID.randomUUID()), pointId, false),
                "a share target must be a known player");
        config.set("max-beds", 1);
        config.set("link-worlds", false);
        require(!(boolean) accept.invoke(null, recipient, request)
                        && lastMessage(messages).endsWith(plugin.message("max-beds-message", "")),
                "an invitation cannot exceed the recipient's current quota in the point's world");
        requireOwners(pointId, ownerId);
        require(store.getShareInvite(request.inviteId()) != null, "a failed eligibility check preserves the request");
        config.set("max-beds", Math.max(2, maxBeds));

        String replacementId = UUID.randomUUID().toString();
        execute("UPDATE bed_blocks SET bed_uuid = '" + replacementId + "' WHERE bed_uuid = '" + pointId + "'");
        require(!(boolean) send.invoke(null, owner, knownRecipient, pointId, false)
                        && lastMessage(messages).contains("no longer exists"), "sharing rejects the replacement block");
        require(!(boolean) accept.invoke(null, recipient, request) && lastMessage(messages).contains("no longer exists"),
                "acceptance rejects a replacement block even with spare quota");
        requireOwners(pointId, ownerId);
        execute("UPDATE bed_blocks SET bed_uuid = '" + pointId + "' WHERE bed_uuid = '" + replacementId + "'");
        execute("ALTER TABLE bed_blocks RENAME TO bed_blocks_unavailable");
        try {
            require(!(boolean) accept.invoke(null, recipient, request) && lastMessage(messages).contains("cannot be verified"),
                    "unverifiable identity is shown and the request remains pending");
            requireOwners(pointId, ownerId);
            require(store.getShareInvite(request.inviteId()) != null, "verification failure leaves the invite intact");
        } finally {
            execute("ALTER TABLE bed_blocks_unavailable RENAME TO bed_blocks");
        }
        require((boolean) accept.invoke(null, recipient, request), "an eligible fresh selection succeeds after recovery");
        requireOwners(pointId, ownerId, recipientId);
        config.set("max-beds", maxBeds);
        config.set("link-worlds", linked);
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
        OfflinePlayer targetPlayer = knownOfflinePlayer(target);
        List<String> messages = new ArrayList<>();
        Player admin = actor(UUID.randomUUID(), messages);
        Method grant = privateMethod(AdminBedsMenuHandler.class, "grantRespawnPointToPlayer",
                Player.class, OfflinePlayer.class, OfflinePlayer.class, String.class, boolean.class);
        plugin.getConfig().set("exclusive-bed", true);

        String replacement = UUID.randomUUID().toString();
        execute("UPDATE respawn_anchors SET anchor_uuid = '" + replacement + "' WHERE anchor_uuid = '" + uuid + "'");
        require(!(boolean) grant.invoke(null, admin, targetPlayer, ownerPlayer, uuid, true)
                        && lastMessage(messages).contains("no longer exists"),
                "a staff grant cannot transfer a replacement anchor");
        requireOwners(uuid, owner);
        execute("UPDATE respawn_anchors SET anchor_uuid = '" + uuid + "' WHERE anchor_uuid = '" + replacement + "'");

        withFailedWrite("DELETE ON pending_share_invites", () -> {
            require(!(boolean) grant.invoke(null, admin, targetPlayer, ownerPlayer, uuid, true), "failed grant reports failure");
            requireOwners(uuid, owner);
            requireList(owner, uuid);
            requireList(target);
            require(store.getShareInvite(fulfilled.inviteId()) != null, "fulfilled invite survives failed grant");
            require(store.getShareInvite(other.inviteId()) != null, "other invite survives failed grant");
            require(store.readPendingMessages(target).isEmpty(), "failed grant sent no offline success notice");
            require(lastMessage(messages).startsWith(ChatColor.RED.toString()), "admin sees only failure");
            require(!auditContains(uuid), "failed grant emitted no success audit entry");
        });

        require((boolean) grant.invoke(null, admin, targetPlayer, ownerPlayer, uuid, true), "admin transfer succeeds on retry");
        requireOwners(uuid, target);
        require(store.getShareInvite(fulfilled.inviteId()) == null, "grant consumes the fulfilled invitation");
        require(store.getShareInvite(other.inviteId()) == null, "grant consumes the former owner's remaining invitation");
        require(store.readPendingMessages(target).size() == 1, "committed grant sends one offline notice");
        require(auditContains(uuid), "committed grant emitted a success audit entry");

        plugin.getConfig().set("exclusive-bed", false);
        ShareInvite copied = invite(target, otherTarget, uuid, false);
        ShareInvite stillValid = invite(target, owner, uuid, false);
        require(!(boolean) grant.invoke(null, admin, Bukkit.getOfflinePlayer(otherTarget), targetPlayer, uuid, false),
                "a random offline UUID is ineligible for a staff grant");
        Block otherBed = RegistrationQuotaProbe.placeBed(world, 48);
        seed(otherTarget, otherBed, registerPhysical(otherBed));
        int maxBeds = plugin.getConfig().getInt("max-beds");
        plugin.getConfig().set("max-beds", 1);
        require(!(boolean) grant.invoke(null, admin, knownOfflinePlayer(otherTarget), targetPlayer, uuid, true),
                "a stale staff transfer cannot commit after switching to copies");
        require((boolean) grant.invoke(null, admin, knownOfflinePlayer(otherTarget), targetPlayer, uuid, false),
                "a nonexclusive admin grant copies and intentionally bypasses a known offline recipient's full quota");
        plugin.getConfig().set("max-beds", maxBeds);
        requireOwners(uuid, target, otherTarget);
        require(store.getShareInvite(copied.inviteId()) == null, "copy consumes fulfilled invitation");
        require(store.getShareInvite(stillValid.inviteId()) != null, "copy retains invitation for a different recipient");
        require(store.acceptShareInvite(stillValid, owner, "Sender", 53).status() == OwnershipStatus.COMMITTED,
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

    private void destructionRollsBackAndReplays(Block block, boolean anchor) throws Exception {
        String oldId = registerPhysical(block);
        String legacyId = oldId.toUpperCase(Locale.ROOT);
        UUID owner = UUID.randomUUID();
        UUID coOwner = UUID.randomUUID();
        UUID target = UUID.randomUUID();
        String fallback = UUID.randomUUID().toString();
        seed(owner, block, legacyId, fallback);
        seed(coOwner, block, oldId);
        ShareInvite oldInvite = invite(owner, target, legacyId, false);
        var captured = store.captureDestroyedPoint(block, anchor);
        require(captured != null && oldId.equals(captured.uuid()), "destruction captured the physical UUID");
        store.recordDestroyedPoints(List.of(captured));

        String registry = anchor ? "respawn_anchors" : "bed_blocks";
        for (String write : List.of("DELETE ON " + registry, "DELETE ON pending_share_invites",
                "INSERT ON pending_messages WHEN NEW.player_uuid = '" + coOwner + "'")) {
            withFailedWrite(write, () -> {
                require(store.retryDestroyedPoints().isEmpty(), "failed destruction returns no committed notices");
                require(store.readOwnedPoint(owner, legacyId) != null && store.readOwnedPoint(coOwner, oldId) != null,
                        "failed destruction preserves both owners and their stored IDs");
                require(store.readOwnedPoint(owner, legacyId).isPrimary(), "failed destruction rolls back primary change");
                require(store.getShareInvite(oldInvite.inviteId()) != null, "failed destruction keeps the invite");
                require(store.readPendingMessages(owner).isEmpty() && store.readPendingMessages(coOwner).isEmpty(),
                        "failed destruction rolls back every notice");
                require(BedsUtils.verifyRespawnPoint(store.readOwnedPoint(owner, legacyId), legacyId)
                        == BedsUtils.Presence.UNVERIFIABLE, "the same-shaped block cannot prove the old binding");
                require(store.acceptShareInvite(oldInvite, target, "Owner", 53).status()
                        == OwnershipStatus.POINT_UNVERIFIABLE, "an invite cannot use a binding awaiting destruction");
                require(store.grantRespawnPoint(owner, target, legacyId, plugin.getConfig().getBoolean("exclusive-bed"))
                        .status() == OwnershipStatus.POINT_UNVERIFIABLE, "staff cannot grant the uncertain binding");
            });
        }

        Path journal = plugin.getDataFolder().toPath().resolve("destroyed-points.pending");
        byte[] beforeCommit = Files.readAllBytes(journal);
        String freshId = UUID.randomUUID().toString();
        UUID freshOwner = UUID.randomUUID();
        String column = anchor ? "anchor_uuid" : "bed_uuid";
        try (var statement = db.prepareStatement("UPDATE " + registry + " SET " + column + " = ? WHERE " + column + " = ?")) {
            statement.setString(1, freshId);
            statement.setString(2, oldId);
            require(statement.executeUpdate() == 1, "fixture installed a fresh binding before the old retry");
        }
        seed(freshOwner, block, freshId);
        ShareInvite freshInvite = invite(freshOwner, target, freshId, false);
        require(freshId.equals(BedsUtils.getRespawnPointUuid(block)), "a captured old ID does not hide the fresh binding");

        try (var reopened = new PlayerBedStore(plugin)) {
            var committed = reopened.retryDestroyedPoints();
            require(committed.keySet().equals(Set.of(owner, coOwner)), "reopened store retries both old owners");
            require(committed.get(owner).equals(reopened.readPendingMessages(owner))
                            && committed.get(coOwner).equals(reopened.readPendingMessages(coOwner)),
                    "the committed notices retain the stored IDs");
            require(reopened.readOwnedPoint(owner, fallback).isPrimary(), "successful destruction promotes the fallback");
            require(reopened.getShareInvite(oldInvite.inviteId()) == null, "mixed-case invite was removed");
        }
        requireOwners(oldId);
        require(store.readOwnedPoint(owner, legacyId) == null, "legacy ownership was removed with its stored casing");
        require(store.retryDestroyedPoints().isEmpty(), "retry from the original store adds no notices");
        require(freshId.equals(BedsUtils.getRespawnPointUuid(block)) && store.readOwnedPoint(freshOwner, freshId) != null
                && store.getShareInvite(freshInvite.inviteId()) != null, "retry leaves the new registry, owner and invite intact");

        var notices = store.readPendingMessages(owner);
        Files.write(journal, beforeCommit);
        try (var reopened = new PlayerBedStore(plugin)) {
            require(reopened.retryDestroyedPoints().isEmpty(), "replay after commit produces no new notice");
            require(reopened.readPendingMessages(owner).equals(notices), "replay preserves existing notice IDs");
        }
        require(freshId.equals(BedsUtils.getRespawnPointUuid(block)), "post-commit replay cannot remove the new UUID");
    }

    private void legacyBedBindingConflicts() throws Exception {
        Block head = RegistrationQuotaProbe.placeBed(world, 64);
        Block other = RegistrationQuotaProbe.placeBed(world, 68);
        String id = UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        var migration = new LegacyBedMigrationListener(plugin.getBedBlockStore());
        migration.onBlockEntityRemoval(legacyBedEvent(head, id));
        migration.onBlockEntityRemoval(legacyBedEvent(head, id.toLowerCase(Locale.ROOT)));
        require(id.equals(BedsUtils.getRespawnPointUuid(head)), "idempotent PDC replay preserves stored casing");
        for (var conflict : List.of(head, other)) {
            String duplicate = conflict.equals(head) ? UUID.randomUUID().toString() : id;
            try {
                migration.onBlockEntityRemoval(legacyBedEvent(conflict, duplicate));
                throw new AssertionError("A contradictory legacy bed binding was silently ignored");
            } catch (IllegalStateException expected) {
                require(expected.getCause() instanceof SQLException, "the registry reports a conflicting insert");
            }
        }
        require(id.equals(BedsUtils.getRespawnPointUuid(head)) && BedsUtils.getRespawnPointUuid(other) == null,
                "legacy conflicts leave the original registry unchanged");
    }

    private AsyncServerDataFixerRemoveBlockEntityEvent legacyBedEvent(Block head, String id) {
        var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        data.set(PluginKeys.uuid(), PersistentDataType.STRING, id);
        return new AsyncServerDataFixerRemoveBlockEntityEvent(world.key(), Key.key("minecraft:bed"),
                Position.block(head.getX(), head.getY(), head.getZ()), data);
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
        AuditLogChecks.awaitWrites();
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

    private Player actor(UUID uuid, List<String> messages) {
        var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        return (Player) Proxy.newProxyInstance(OwnershipTransactionChecks.class.getClassLoader(),
                new Class<?>[] {Player.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uuid;
                    case "getName" -> "OwnershipProbe";
                    case "getWorld" -> world;
                    case "isConnected" -> true;
                    case "getPlayer" -> proxy;
                    case "getEffectivePermissions" -> Set.of();
                    case "getPersistentDataContainer" -> data;
                    case "hasPermission" -> RustBeds.ADMIN_PERMISSION.equals(args[0]);
                    case "sendMessage" -> {
                        messages.add(String.valueOf(args[0]));
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private OfflinePlayer knownOfflinePlayer(UUID id) {
        var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        return (OfflinePlayer) Proxy.newProxyInstance(OwnershipTransactionChecks.class.getClassLoader(),
                new Class<?>[] {OfflinePlayer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "KnownOfflineProbe";
                    case "getPlayer" -> null;
                    case "hasPlayedBefore" -> true;
                    case "getPersistentDataContainer" -> data;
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
