package me.happy.rustbeds.utils;

import io.papermc.paper.persistence.PersistentDataContainerView;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.models.ShareInvite;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public class PlayerBedStore implements AutoCloseable {
    private static final String DATABASE_FILE_NAME = "respawn-points.db";
    private static final String LEGACY_YAML_MIGRATED_KEY = "legacy-bed-ownership-yaml-migrated";
    private static final String INSERT_POINT = """
            INSERT INTO player_beds (player_uuid, bed_uuid, respawn_point_type, bed_name, bed_material,
                bed_coords, bed_spawn_coords, bed_world, bed_cooldown, is_primary, shared_by_name)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final RustBeds plugin;
    private final File databaseFile;

    private Connection connection;

    public PlayerBedStore(RustBeds plugin) {
        this.plugin = plugin;
        this.databaseFile = new File(plugin.getDataFolder(), DATABASE_FILE_NAME);
        reload();
    }

    public synchronized void reload() {
        ensureConnection();
        initializeSchema();
        Map<UUID, LegacyImportResult> failedPlayerImports = new LinkedHashMap<>();
        for (OfflinePlayer player : plugin.getServer().getOfflinePlayers()) {
            LegacyImportResult result = importLegacyBeds(player);
            if (result.failed()) {
                failedPlayerImports.put(player.getUniqueId(), result);
            }
        }
        migrateLegacyOwnershipYaml(failedPlayerImports);
    }

    public synchronized LegacyImportResult importLegacyBeds(OfflinePlayer player) {
        if (player == null) {
            return LegacyImportResult.SOURCE_MISSING;
        }

        UUID playerId = player.getUniqueId();
        try {
            if (isLegacyImportComplete(playerId.toString())) {
                return LegacyImportResult.ALREADY_IMPORTED;
            }
        } catch (SQLException | RuntimeException exception) {
            return legacyPlayerStorageFailure(playerId, exception);
        }

        PlayerBedsData legacyData;
        try {
            PersistentDataContainerView playerData = player.getPersistentDataContainer();
            if (!playerData.has(PluginKeys.beds())) {
                return LegacyImportResult.SOURCE_MISSING;
            }
            legacyData = playerData.get(PluginKeys.beds(), PluginKeys.bedsDataType());
            if (legacyData == null) {
                throw new IllegalArgumentException("Legacy player beds could not be decoded");
            }
            Set<String> ids = new HashSet<>();
            for (String uuid : legacyData.getPlayerBedData().keySet()) {
                if (!ids.add(uuid.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Duplicate respawn point UUID " + uuid);
                }
            }
        } catch (IllegalArgumentException exception) {
            logSqlWarning("Malformed legacy beds for " + playerId, exception);
            return LegacyImportResult.MALFORMED_SOURCE;
        } catch (RuntimeException exception) {
            logSqlWarning("Could not read legacy beds for " + playerId, exception);
            return LegacyImportResult.SOURCE_READ_FAILED;
        }

        try {
            return transaction(() -> {
                if (isLegacyImportComplete(playerId.toString())) {
                    return LegacyImportResult.ALREADY_IMPORTED;
                }
                importMissingPlayerBeds(playerId, legacyData);
                markLegacyImportComplete(playerId.toString());
                return LegacyImportResult.IMPORTED;
            });
        } catch (SQLException | RuntimeException exception) {
            return legacyPlayerStorageFailure(playerId, exception);
        }
    }

    private LegacyImportResult legacyPlayerStorageFailure(UUID playerId, Exception exception) {
        logSqlWarning("Could not store legacy beds for " + playerId, exception);
        return LegacyImportResult.STORAGE_FAILED;
    }

    private void importMissingPlayerBeds(UUID playerId, PlayerBedsData legacyData) throws SQLException {
        PlayerBedsData saved = readPlayerBeds(playerId);
        if (saved.getPlayerBedData().isEmpty()) {
            replacePlayerBeds(playerId, legacyData);
            return;
        }
        // Keep metadata and primary selection for current SQLite rows.
        if (saved.normalizePrimarySelection()) {
            writePrimarySelection(playerId, saved);
        }
        Set<String> existing = new HashSet<>();
        for (String uuid : saved.getPlayerBedData().keySet()) {
            existing.add(uuid.toLowerCase(Locale.ROOT));
        }
        try (PreparedStatement statement = connection.prepareStatement(INSERT_POINT)) {
            for (var entry : legacyData.getPlayerBedData().entrySet()) {
                if (existing.add(entry.getKey().toLowerCase(Locale.ROOT))) {
                    BedData point = entry.getValue().copy();
                    point.setPrimary(false);
                    insertPoint(statement, playerId, entry.getKey(), point);
                }
            }
        }
    }

    synchronized boolean hasPendingLegacyBeds(OfflinePlayer player) throws SQLException {
        return player.getPersistentDataContainer().has(PluginKeys.beds())
                && !isLegacyImportComplete(player.getUniqueId().toString());
    }

    public synchronized PlayerBedsData loadPlayerBeds(UUID playerId) {
        ensureConnection();

        PlayerBedsData playerBedsData;
        try {
            playerBedsData = readPlayerBeds(playerId);
        } catch (SQLException exception) {
            logSqlWarning("Could not load player beds for " + playerId, exception);
            return null;
        }

        if (playerBedsData.getPlayerBedData().isEmpty()) {
            return null;
        }

        if (playerBedsData.normalizePrimarySelection()) {
            savePlayerBeds(playerId, playerBedsData);
        }
        return playerBedsData;
    }

    synchronized PlayerBedsData readPlayerBeds(UUID playerId) throws SQLException {
        PlayerBedsData playerBedsData = new PlayerBedsData();
        String sql = "SELECT bed_uuid, respawn_point_type, bed_name, bed_material, bed_coords, "
                + "bed_spawn_coords, bed_world, bed_cooldown, is_primary, shared_by_name "
                + "FROM player_beds WHERE player_uuid = ?";
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, playerId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    String bedUuid = resultSet.getString("bed_uuid");
                    BedData.RespawnPointType pointType = parseRespawnPointType(resultSet.getString("respawn_point_type"));
                    Material material = resolveMaterial(resultSet.getString("bed_material"), pointType);
                    BedData bedData = new BedData(
                            pointType,
                            resultSet.getString("bed_name"),
                            material,
                            resultSet.getString("bed_coords"),
                            resultSet.getString("bed_spawn_coords"),
                            resultSet.getString("bed_world"),
                            resultSet.getLong("bed_cooldown"),
                            resultSet.getInt("is_primary") == 1,
                            resultSet.getString("shared_by_name")
                    );
                    playerBedsData.getPlayerBedData().put(bedUuid, bedData);
                }
            }
        }
        return playerBedsData;
    }

    public synchronized boolean savePlayerBeds(UUID playerId, PlayerBedsData playerBedsData) {
        try {
            writePlayerBeds(playerId, playerBedsData);
            return true;
        } catch (SQLException | RuntimeException exception) {
            logSqlWarning("Could not save player beds for " + playerId, exception);
            return false;
        }
    }

    synchronized void writePlayerBeds(UUID playerId, PlayerBedsData playerBedsData) throws SQLException {
        Objects.requireNonNull(playerId, "Missing player UUID");
        if (playerBedsData != null) {
            playerBedsData.validateForStorage();
        }
        transaction(() -> {
            replacePlayerBeds(playerId, playerBedsData);
            return null;
        });
    }

    private void replacePlayerBeds(UUID playerId, PlayerBedsData playerBedsData) throws SQLException {
        if (playerBedsData == null || playerBedsData.getPlayerBedData().isEmpty()) {
            deleteMatchingRows("player_beds", "player_uuid = ?", playerId.toString());
            return;
        }
        playerBedsData.normalizePrimarySelection();
        try (PreparedStatement statement = connection.prepareStatement(INSERT_POINT)) {
            int expectedRows = 0;
            for (var entry : playerBedsData.getPlayerBedData().entrySet()) {
                bindPoint(statement, playerId, entry.getKey(), entry.getValue());
                statement.addBatch();
                expectedRows++;
            }
            deleteMatchingRows("player_beds", "player_uuid = ?", playerId.toString());
            int[] counts = statement.executeBatch();
            if (counts.length != expectedRows) {
                throw new SQLException("Incomplete replacement of ownership for " + playerId);
            }
            for (int count : counts) {
                if (count != 1) {
                    throw new SQLException("Could not insert replacement ownership for " + playerId);
                }
            }
        }
    }

    private void insertPoint(PreparedStatement statement, UUID playerId, String uuid, BedData point)
            throws SQLException {
        bindPoint(statement, playerId, uuid, point);
        if (statement.executeUpdate() != 1) {
            throw new SQLException("Could not insert ownership of " + uuid + " for " + playerId);
        }
    }

    private void bindPoint(PreparedStatement statement, UUID playerId, String uuid, BedData point)
            throws SQLException {
        statement.setString(1, playerId.toString());
        statement.setString(2, uuid);
        statement.setString(3, point.getRespawnPointType().name());
        statement.setString(4, point.hasCustomName() ? point.getBedName() : null);
        statement.setString(5, point.getBedMaterial().name());
        statement.setString(6, point.getBedCoords());
        statement.setString(7, point.getBedSpawnCoords());
        statement.setString(8, point.getBedWorld());
        statement.setLong(9, point.getBedCooldown());
        statement.setInt(10, point.isPrimary() ? 1 : 0);
        statement.setString(11, point.getSharedByName());
    }

    public synchronized BedData readOwnedPoint(UUID playerId, String uuid) throws SQLException {
        return readPlayerBeds(playerId).getPlayerBedData().get(uuid);
    }

    public synchronized BedData removePlayerBed(UUID playerId, String uuid) throws SQLException {
        return transaction(() -> {
            BedData removed = removeOwnership(playerId, uuid);
            if (removed == null) {
                return null;
            }
            if (hasAnyKnownOwner(uuid)) {
                deleteInvites("bed_uuid = ? AND sender_uuid = ?", uuid, playerId.toString());
            } else {
                deleteInvites("bed_uuid = ?", uuid);
                clearRegistryUuid(uuid, removed.isRespawnAnchor());
            }
            return removed;
        });
    }

    public synchronized Map<UUID, BedData> removeDestroyedPoint(String uuid, boolean anchor) throws SQLException {
        return transaction(() -> {
            Map<UUID, BedData> removed = new LinkedHashMap<>();
            for (UUID owner : getOwners(uuid)) {
                BedData point = removeOwnership(owner, uuid);
                if (point == null) {
                    throw new SQLException("Could not remove ownership of " + uuid + " for " + owner);
                }
                removed.put(owner, point);
            }
            if (hasAnyKnownOwner(uuid)) {
                throw new SQLException("Owners remain for destroyed respawn point " + uuid);
            }
            deleteInvites("bed_uuid = ?", uuid);
            clearRegistryUuid(uuid, anchor);
            return removed;
        });
    }

    private BedData removeOwnership(UUID playerId, String uuid) throws SQLException {
        PlayerBedsData points = readPlayerBeds(playerId);
        BedData removed = points.getPlayerBedData().get(uuid);
        if (removed != null) {
            points.removeBed(uuid);
            deletePoint(playerId, uuid);
            writePrimarySelection(playerId, points);
        }
        return removed;
    }

    private void deletePoint(UUID playerId, String uuid) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM player_beds WHERE player_uuid = ? AND bed_uuid = ?")) {
            statement.setString(1, playerId.toString());
            statement.setString(2, uuid);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not delete ownership of " + uuid + " for " + playerId);
            }
        }
    }

    private void writePrimarySelection(UUID playerId, PlayerBedsData points) throws SQLException {
        String primaryUuid = points.getPlayerBedData().entrySet().stream()
                .filter(entry -> entry.getValue().isPrimary())
                .map(Map.Entry::getKey)
                .findFirst().orElse(null);
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE player_beds SET is_primary = (bed_uuid IS ?)
                WHERE player_uuid = ? AND is_primary != (bed_uuid IS ?)
                """)) {
            statement.setString(1, primaryUuid);
            statement.setString(2, playerId.toString());
            statement.setString(3, primaryUuid);
            statement.executeUpdate();
        }
    }

    private void clearRegistryUuid(String uuid, boolean anchor) throws SQLException {
        try {
            if (anchor) {
                deleteMatchingRows("respawn_anchors", "anchor_uuid = ?", uuid);
            } else {
                deleteMatchingRows("bed_blocks", "bed_uuid = ?", uuid);
            }
        } catch (SQLException exception) {
            throw new SQLException("Registry cleanup failed for " + uuid + ": " + exception.getMessage(), exception);
        }
    }

    public record OwnershipChange(OwnershipStatus status, BedData point) {}

    public enum OwnershipStatus {
        COMMITTED,
        SOURCE_MISSING,
        ALREADY_OWNED,
        INVITE_UNAVAILABLE
    }

    public synchronized OwnershipChange acceptShareInvite(ShareInvite invite, UUID recipient, String sharedByName)
            throws SQLException {
        return transaction(() -> {
            ShareInvite saved = readShareInvite(invite.inviteId());
            if (!invite.equals(saved) || !recipient.equals(saved.targetId())
                    || saved.isExpired(System.currentTimeMillis())) {
                return new OwnershipChange(OwnershipStatus.INVITE_UNAVAILABLE, null);
            }
            return changeOwnership(saved.senderId(), recipient, saved.bedUuid(), saved.transferOwnership(),
                    sharedByName, true);
        });
    }

    public synchronized OwnershipChange grantRespawnPoint(UUID owner, UUID recipient, String uuid, boolean transfer)
            throws SQLException {
        return transaction(() -> changeOwnership(owner, recipient, uuid, transfer, null, false));
    }

    private OwnershipChange changeOwnership(UUID owner, UUID recipient, String uuid, boolean transfer,
            String sharedByName, boolean fromInvite) throws SQLException {
        PlayerBedsData source = readPlayerBeds(owner);
        if (!source.hasBed(uuid)) {
            return new OwnershipChange(OwnershipStatus.SOURCE_MISSING, null);
        }
        PlayerBedsData target = readPlayerBeds(recipient);
        if (target.hasBed(uuid)) {
            return new OwnershipChange(OwnershipStatus.ALREADY_OWNED, null);
        }

        source.normalizePrimarySelection();
        target.normalizePrimarySelection();
        if (fromInvite) {
            source.shareBed(target, uuid, transfer, sharedByName);
        } else {
            source.grantBed(target, uuid, transfer);
        }
        BedData added = target.getPlayerBedData().get(uuid);
        try (PreparedStatement statement = connection.prepareStatement(INSERT_POINT)) {
            insertPoint(statement, recipient, uuid, added);
        }
        writePrimarySelection(recipient, target);
        if (transfer) {
            deletePoint(owner, uuid);
            writePrimarySelection(owner, source);
            deleteInvites("bed_uuid = ? AND (target_uuid = ? OR sender_uuid = ?)",
                    uuid, recipient.toString(), owner.toString());
        } else {
            deleteInvites("bed_uuid = ? AND target_uuid = ?", uuid, recipient.toString());
        }
        return new OwnershipChange(OwnershipStatus.COMMITTED, added);
    }

    private void deleteInvites(String condition, String... values) throws SQLException {
        deleteMatchingRows("pending_share_invites", condition, values);
    }

    private void deleteMatchingRows(String table, String condition, String... values) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + table + " WHERE " + condition);
             PreparedStatement check = connection.prepareStatement(
                     "SELECT 1 FROM " + table + " WHERE " + condition + " LIMIT 1")) {
            for (int i = 0; i < values.length; i++) {
                delete.setString(i + 1, values[i]);
                check.setString(i + 1, values[i]);
            }
            delete.executeUpdate();
            try (ResultSet rows = check.executeQuery()) {
                if (rows.next()) {
                    throw new SQLException("Could not delete matching rows from " + table);
                }
            }
        }
    }

    public synchronized Set<UUID> getOwners(String bedUuid) throws SQLException {
        Set<UUID> owners = new LinkedHashSet<>();
        String sql = "SELECT player_uuid FROM player_beds WHERE bed_uuid = ?";
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, bedUuid);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    UUID owner = parseUuid(resultSet.getString("player_uuid"));
                    if (owner == null) {
                        throw new SQLException("Invalid owner UUID for " + bedUuid);
                    }
                    owners.add(owner);
                }
            }
        }
        return owners;
    }

    public synchronized boolean hasAnyKnownOwner(String bedUuid) throws SQLException {
        String sql = "SELECT 1 FROM player_beds WHERE bed_uuid = ? LIMIT 1";
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, bedUuid);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    public synchronized boolean hasOwnerOtherThan(String bedUuid, UUID playerId) throws SQLException {
        String sql = "SELECT 1 FROM player_beds WHERE bed_uuid = ? AND lower(player_uuid) != lower(?) LIMIT 1";
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, bedUuid);
            statement.setString(2, playerId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    public synchronized List<UUID> getPlayersWithBeds() throws SQLException {
        List<UUID> playerIds = new ArrayList<>();
        String sql = "SELECT DISTINCT player_uuid FROM player_beds";
        try (PreparedStatement statement = database().prepareStatement(sql);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                UUID playerId = parseUuid(resultSet.getString("player_uuid"));
                if (playerId == null) {
                    throw new SQLException("Invalid owner UUID in player_beds");
                }
                playerIds.add(playerId);
            }
        }

        return playerIds;
    }

    public synchronized boolean queuePendingMessage(UUID playerId, String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        try {
            openConnection();
            insertPendingMessage(playerId, message);
            return true;
        } catch (SQLException exception) {
            logSqlWarning("Could not queue pending bed message for " + playerId, exception);
            return false;
        }
    }

    private void insertPendingMessage(UUID playerId, String message) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO pending_messages (player_uuid, message) VALUES (?, ?)")) {
            statement.setString(1, playerId.toString());
            statement.setString(2, message);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not insert pending message for " + playerId);
            }
        }
    }

    public synchronized List<String> consumePendingMessages(UUID playerId) {
        try {
            return transaction(() -> {
                List<String> messages = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT message FROM pending_messages WHERE player_uuid = ? ORDER BY id ASC")) {
                    statement.setString(1, playerId.toString());
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) {
                            messages.add(rows.getString("message"));
                        }
                    }
                }
                if (!messages.isEmpty()) {
                    deleteMatchingRows("pending_messages", "player_uuid = ?", playerId.toString());
                }
                return messages;
            });
        } catch (SQLException exception) {
            logSqlWarning("Could not consume pending bed messages for " + playerId, exception);
            return List.of();
        }
    }

    public synchronized ShareInvite createShareInvite(UUID senderId, String senderName, UUID targetId,
            String targetName, String bedUuid, boolean transferOwnership, long expiresAt) {
        UUID inviteId = UUID.randomUUID();
        long createdAt = System.currentTimeMillis();
        try {
            return transaction(() -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM pending_share_invites WHERE expires_at <= ?")) {
                    statement.setLong(1, createdAt);
                    statement.executeUpdate();
                }
                deleteInvites("sender_uuid = ? AND target_uuid = ? AND bed_uuid = ?",
                        senderId.toString(), targetId.toString(), bedUuid);
                String sql = """
                        INSERT INTO pending_share_invites (invite_uuid, sender_uuid, sender_name, target_uuid,
                            target_name, bed_uuid, transfer_ownership, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """;
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, inviteId.toString());
                    statement.setString(2, senderId.toString());
                    statement.setString(3, senderName);
                    statement.setString(4, targetId.toString());
                    statement.setString(5, targetName);
                    statement.setString(6, bedUuid);
                    statement.setInt(7, transferOwnership ? 1 : 0);
                    statement.setLong(8, createdAt);
                    statement.setLong(9, expiresAt);
                    if (statement.executeUpdate() != 1) {
                        throw new SQLException("Could not insert share invite " + inviteId);
                    }
                }
                return new ShareInvite(inviteId, senderId, senderName, targetId, targetName, bedUuid,
                        transferOwnership, createdAt, expiresAt);
            });
        } catch (SQLException exception) {
            logSqlWarning("Could not create pending share invite for " + targetId, exception);
            return null;
        }
    }

    public synchronized ShareInvite getShareInvite(UUID inviteId) {
        ensureConnection();

        try {
            ShareInvite invite = readShareInvite(inviteId);
            return invite == null || invite.isExpired(System.currentTimeMillis()) ? null : invite;
        } catch (SQLException exception) {
            logSqlWarning("Could not load pending share invite " + inviteId, exception);
            return null;
        }
    }

    private ShareInvite readShareInvite(UUID inviteId) throws SQLException {
        String sql = "SELECT invite_uuid, sender_uuid, sender_name, target_uuid, target_name, bed_uuid, "
                + "transfer_ownership, created_at, expires_at FROM pending_share_invites WHERE invite_uuid = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, inviteId.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    return mapShareInvite(resultSet);
                }
            }
        }

        return null;
    }

    public synchronized List<ShareInvite> getPendingShareInvites(UUID targetId) {
        ensureConnection();

        List<ShareInvite> invites = new ArrayList<>();
        String sql = "SELECT invite_uuid, sender_uuid, sender_name, target_uuid, target_name, bed_uuid, "
                + "transfer_ownership, created_at, expires_at FROM pending_share_invites "
                + "WHERE target_uuid = ? AND expires_at > ? ORDER BY created_at ASC";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, targetId.toString());
            statement.setLong(2, System.currentTimeMillis());
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    ShareInvite invite = mapShareInvite(resultSet);
                    if (invite != null) {
                        invites.add(invite);
                    }
                }
            }
        } catch (SQLException exception) {
            logSqlWarning("Could not load pending share invites for " + targetId, exception);
        }

        return invites;
    }

    public synchronized boolean deleteShareInvite(UUID inviteId) {
        try (PreparedStatement statement = database().prepareStatement(
                "DELETE FROM pending_share_invites WHERE invite_uuid = ?")) {
            statement.setString(1, inviteId.toString());
            return statement.executeUpdate() > 0;
        } catch (SQLException exception) {
            logSqlWarning("Could not delete pending share invite " + inviteId, exception);
            return false;
        }
    }

    @Override
    public synchronized void close() {
        Connection db = connection;
        connection = null;
        if (db == null) {
            return;
        }

        try {
            db.close();
        } catch (SQLException | RuntimeException exception) {
            logSqlWarning("Could not close respawn point database", exception);
        }
    }

    private void ensureConnection() {
        try {
            openConnection();
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not open respawn point database", exception);
        }
    }

    private void openConnection() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            return;
        }
        File parent = databaseFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.getAbsolutePath());
    }

    private Connection database() throws SQLException {
        openConnection();
        return connection;
    }

    private <T> T transaction(SqliteTransactions.Work<T> work) throws SQLException {
        return SqliteTransactions.run(database(), work, this::close, plugin.getLogger());
    }

    private void initializeSchema() {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS player_beds (
                        player_uuid TEXT NOT NULL,
                        bed_uuid TEXT NOT NULL,
                        respawn_point_type TEXT NOT NULL,
                        bed_name TEXT,
                        bed_material TEXT NOT NULL,
                        bed_coords TEXT NOT NULL,
                        bed_spawn_coords TEXT NOT NULL,
                        bed_world TEXT NOT NULL,
                        bed_cooldown INTEGER NOT NULL DEFAULT 0,
                        is_primary INTEGER NOT NULL DEFAULT 0,
                        shared_by_name TEXT,
                        PRIMARY KEY (player_uuid, bed_uuid)
                    )
                    """);
            ensurePlayerBedsColumn(statement, "shared_by_name", "TEXT");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_player_beds_bed_uuid ON player_beds (bed_uuid)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_player_beds_player_uuid ON player_beds (player_uuid)");
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS pending_messages (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        player_uuid TEXT NOT NULL,
                        message TEXT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS pending_share_invites (
                        invite_uuid TEXT PRIMARY KEY,
                        sender_uuid TEXT NOT NULL,
                        sender_name TEXT NOT NULL,
                        target_uuid TEXT NOT NULL,
                        target_name TEXT NOT NULL,
                        bed_uuid TEXT NOT NULL,
                        transfer_ownership INTEGER NOT NULL DEFAULT 0,
                        created_at INTEGER NOT NULL,
                        expires_at INTEGER NOT NULL
                    )
                    """);
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pending_share_invites_target "
                    + "ON pending_share_invites (target_uuid, expires_at)");
            statement.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_pending_share_invites_unique "
                    + "ON pending_share_invites (sender_uuid, target_uuid, bed_uuid)");
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS legacy_player_imports (
                        player_uuid TEXT PRIMARY KEY,
                        imported_at INTEGER NOT NULL
                    )
                    """);
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not initialize respawn point database schema", exception);
        }
    }

    synchronized LegacyImportResult migrateLegacyOwnershipYaml(Map<UUID, LegacyImportResult> failedPlayerImports) {
        try {
            return LegacyYaml.migrate(database(), plugin.getDataFolder().toPath().resolve("bed-ownership.yml"),
                    LEGACY_YAML_MIGRATED_KEY, root -> prepareLegacyOwnership(root, failedPlayerImports), this::close,
                    plugin.getLogger());
        } catch (SQLException | RuntimeException exception) {
            logSqlWarning("Could not store legacy bed-ownership.yml", exception);
            return LegacyImportResult.STORAGE_FAILED;
        }
    }

    private SqliteTransactions.Work<LegacyImportResult> prepareLegacyOwnership(Map<?, ?> root,
            Map<UUID, LegacyImportResult> failedPlayerImports) {
        LegacyYaml.requireSections(root, "owners", "pending-removals", "pending-messages");
        LegacyYaml.section(root, "owners"); // The legacy reverse index is replaced by the authoritative player rows.
        var removals = readLegacyLists(LegacyYaml.section(root, "pending-removals"), true);
        var messages = readLegacyLists(LegacyYaml.section(root, "pending-messages"), false);
        return () -> {
            for (var removal : removals.entrySet()) {
                LegacyImportResult failed = failedPlayerImports.get(removal.getKey());
                if (failed != null && !removal.getValue().isEmpty()) {
                    plugin.getLogger().warning("Deferred legacy ownership import because player data could not be "
                            + "imported for " + removal.getKey());
                    return failed;
                }
            }
            for (var entry : removals.entrySet()) {
                applyLegacyRemovals(entry.getKey(), entry.getValue());
            }
            for (var entry : messages.entrySet()) {
                for (String message : entry.getValue()) {
                    insertLegacyMessage(entry.getKey(), message);
                }
            }
            return LegacyImportResult.IMPORTED;
        };
    }

    private static Map<UUID, Set<String>> readLegacyLists(Map<?, ?> section, boolean removals) {
        String name = removals ? "pending-removals" : "pending-messages";
        Map<UUID, Set<String>> records = new LinkedHashMap<>();
        for (var entry : section.entrySet()) {
            UUID player = UUID.fromString(LegacyYaml.uuid(entry.getKey(), "player UUID in " + name));
            if (!(entry.getValue() instanceof List<?> list)) {
                throw new IllegalArgumentException("Expected a list in " + name + " for " + player);
            }
            Set<String> values = records.computeIfAbsent(player, ignored -> new LinkedHashSet<>());
            for (Object value : list) {
                values.add(removals ? LegacyYaml.uuid(value, "removed point UUID").toLowerCase(Locale.ROOT)
                        : LegacyYaml.text(value, "pending message"));
            }
        }
        return records;
    }

    private void applyLegacyRemovals(UUID player, Set<String> removals) throws SQLException {
        var rowsById = readPlayerBeds(player).getPlayerBedData().keySet().stream().sorted().toList();
        for (String removal : removals) {
            BedData removed = null;
            for (String uuid : rowsById) {
                if (uuid.equalsIgnoreCase(removal)) {
                    BedData point = removeOwnership(player, uuid);
                    if (removed == null) {
                        removed = point;
                    }
                }
            }
            if (removed != null) {
                insertLegacyMessage(player, buildDestroyedMessage(removed));
            }
        }
    }

    private void insertLegacyMessage(UUID player, String message) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT 1 FROM pending_messages WHERE player_uuid = ? AND message = ? LIMIT 1")) {
            statement.setString(1, player.toString());
            statement.setString(2, message);
            try (var rows = statement.executeQuery()) {
                if (rows.next()) {
                    return;
                }
            }
        }
        insertPendingMessage(player, message);
    }

    private boolean isLegacyImportComplete(String playerId) throws SQLException {
        String sql = "SELECT 1 FROM legacy_player_imports WHERE player_uuid = ? LIMIT 1";
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, playerId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private void markLegacyImportComplete(String playerId) throws SQLException {
        String sql = "INSERT INTO legacy_player_imports (player_uuid, imported_at) VALUES (?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, playerId);
            statement.setLong(2, System.currentTimeMillis());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not save legacy import marker for " + playerId);
            }
        }
    }

    private BedData.RespawnPointType parseRespawnPointType(String value) {
        if (value == null || value.isBlank()) {
            return BedData.RespawnPointType.BED;
        }

        try {
            return BedData.RespawnPointType.valueOf(value.toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return BedData.RespawnPointType.BED;
        }
    }

    private Material resolveMaterial(String value, BedData.RespawnPointType respawnPointType) {
        Material material = value == null ? null : Material.matchMaterial(value);
        if (material != null) {
            return material;
        }

        return respawnPointType == BedData.RespawnPointType.ANCHOR
                ? Material.RESPAWN_ANCHOR
                : Material.RED_BED;
    }

    private UUID parseUuid(String value) {
        if (value == null) {
            return null;
        }

        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private ShareInvite mapShareInvite(ResultSet resultSet) throws SQLException {
        UUID inviteId = parseUuid(resultSet.getString("invite_uuid"));
        UUID senderId = parseUuid(resultSet.getString("sender_uuid"));
        UUID targetId = parseUuid(resultSet.getString("target_uuid"));
        if (inviteId == null || senderId == null || targetId == null) {
            return null;
        }

        return new ShareInvite(
                inviteId,
                senderId,
                resultSet.getString("sender_name"),
                targetId,
                resultSet.getString("target_name"),
                resultSet.getString("bed_uuid"),
                resultSet.getInt("transfer_ownership") == 1,
                resultSet.getLong("created_at"),
                resultSet.getLong("expires_at")
        );
    }

    private String buildDestroyedMessage(BedData bedData) {
        if (bedData.hasCustomName()) {
            return ChatColor.RED + plugin.message(
                    bedData.isRespawnAnchor() ? "anchor-destroyed-message" : "bed-destroyed-message",
                    bedData.isRespawnAnchor()
                            ? "Your saved respawn anchor {1} was destroyed and removed."
                            : "Your saved bed {1} was destroyed and removed.")
                    .replace("{1}", bedData.getBedName());
        }

        return ChatColor.RED + plugin.message(
                bedData.isRespawnAnchor() ? "anchor-destroyed-message-location" : "bed-destroyed-message-location",
                bedData.isRespawnAnchor()
                        ? "Your saved respawn anchor at {1} in {2} was destroyed and removed."
                        : "Your saved bed at {1} in {2} was destroyed and removed.")
                .replace("{1}", bedData.formatCoords())
                .replace("{2}", bedData.getBedWorld());
    }

    private void logSqlWarning(String message, Exception exception) {
        plugin.getLogger().warning(message + ": " + exception.getMessage());
    }

    private void ensurePlayerBedsColumn(Statement statement, String columnName, String columnType) throws SQLException {
        try (ResultSet resultSet = statement.executeQuery("PRAGMA table_info(player_beds)")) {
            while (resultSet.next()) {
                if (columnName.equalsIgnoreCase(resultSet.getString("name"))) {
                    return;
                }
            }
        }

        statement.executeUpdate("ALTER TABLE player_beds ADD COLUMN " + columnName + " " + columnType);
    }
}
