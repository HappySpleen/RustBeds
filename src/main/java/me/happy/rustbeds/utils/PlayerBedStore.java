package me.happy.rustbeds.utils;

import io.papermc.paper.persistence.PersistentDataContainerView;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.models.ShareInvite;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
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
    private static final String LEGACY_PLAYER_DISCOVERY_KEY = "legacy-player-discovery-complete";
    private static final String POINT_COLUMNS = "bed_uuid, respawn_point_type, bed_name, bed_material, "
            + "bed_coords, bed_spawn_coords, bed_world, bed_cooldown, is_primary, shared_by_name";
    private static final String SELECT_OWNED_POINTS = "SELECT " + POINT_COLUMNS
            + " FROM player_beds WHERE player_uuid = ?";
    private static final String INSERT_POINT = """
            INSERT INTO player_beds (player_uuid, bed_uuid, respawn_point_type, bed_name, bed_material,
                bed_coords, bed_spawn_coords, bed_world, bed_cooldown, is_primary, shared_by_name)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String UPDATE_PRIMARY_FLAG = """
            UPDATE player_beds SET is_primary = ?
            WHERE player_uuid = ? AND bed_uuid = ? AND is_primary != ?
            """;

    private final RustBeds plugin;
    private final File databaseFile;
    private final DestroyedPointJournal destroyedPoints;
    private final List<DestroyedPoint> unresolvedExplosionCaptures = new ArrayList<>();

    private Connection connection;

    public PlayerBedStore(RustBeds plugin) {
        this.plugin = plugin;
        this.databaseFile = new File(plugin.getDataFolder(), DATABASE_FILE_NAME);
        this.destroyedPoints = new DestroyedPointJournal(databaseFile.toPath().resolveSibling("destroyed-points.pending"));
        reload();
        discoverLegacyPlayers();
    }

    public synchronized void reload() {
        ensureConnection();
        initializeSchema();
        migrateLegacyOwnershipYaml();
    }

    private void discoverLegacyPlayers() {
        try {
            if (LegacyYaml.hasMarker(database(), LEGACY_PLAYER_DISCOVERY_KEY)) {
                return;
            }
            // Even a new database can be opening a world with PDC-only legacy saves.
            boolean complete = true;
            for (OfflinePlayer player : plugin.getServer().getOfflinePlayers()) {
                if (importLegacyBeds(player).failed()) {
                    complete = false;
                }
            }
            if (complete) {
                LegacyYaml.writeMarker(database(), LEGACY_PLAYER_DISCOVERY_KEY);
            }
        } catch (SQLException | RuntimeException exception) {
            logSqlWarning("Could not complete legacy player discovery", exception);
        }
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

        LegacyPoints legacy;
        try {
            PersistentDataContainerView playerData = player.getPersistentDataContainer();
            if (!playerData.has(PluginKeys.beds())) {
                return LegacyImportResult.SOURCE_MISSING;
            }
            byte[] payload = playerData.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY);
            if (payload == null) {
                throw new IllegalArgumentException("Legacy beds key has no byte array");
            }
            legacy = validateLegacyPoints(PluginSerializationUtils.deserializeLegacyBeds(payload), playerId);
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
                return importMissingPlayerBeds(playerId, legacy);
            });
        } catch (SQLException | RuntimeException exception) {
            return legacyPlayerStorageFailure(playerId, exception);
        }
    }

    private LegacyImportResult legacyPlayerStorageFailure(UUID playerId, Exception exception) {
        logSqlWarning("Could not store legacy beds for " + playerId, exception);
        return LegacyImportResult.STORAGE_FAILED;
    }

    private LegacyPoints validateLegacyPoints(PlayerBedsData legacy, UUID playerId) {
        if (legacy == null || legacy.getPlayerBedData() == null) {
            throw new IllegalArgumentException("Legacy player beds could not be decoded");
        }
        PlayerBedsData valid = new PlayerBedsData();
        Map<String, String> seen = new LinkedHashMap<>();
        boolean malformed = false;
        for (Map.Entry<?, ?> entry : legacy.getPlayerBedData().entrySet()) {
            try {
                if (!(entry.getKey() instanceof String id) || !PlayerBedsData.isPointUuid(id)) {
                    throw new IllegalArgumentException("Invalid legacy point UUID");
                }
                String previous = seen.putIfAbsent(id.toLowerCase(Locale.ROOT), id);
                if (previous != null) {
                    valid.getPlayerBedData().remove(previous);
                    throw new IllegalArgumentException("Duplicate legacy point UUID " + id);
                }
                if (!(entry.getValue() instanceof BedData point)) {
                    throw new IllegalArgumentException("Invalid legacy point " + id);
                }
                // Legacy beds serialized before anchors had no type field. The copy applies that BED default.
                BedData normalized = point.copy();
                normalized.validateForStorage();
                valid.getPlayerBedData().put(id, normalized);
            } catch (IllegalArgumentException exception) {
                malformed = true;
                plugin.getLogger().fine("Ignored malformed legacy point for " + playerId + ": " + exception.getMessage());
            }
        }
        return new LegacyPoints(valid, malformed);
    }

    private record LegacyPoints(PlayerBedsData valid, boolean malformed) {
    }

    private LegacyImportResult importMissingPlayerBeds(UUID playerId, LegacyPoints legacy) throws SQLException {
        PointRows current = readPointRows(playerId, null);
        PlayerBedsData saved = current.valid();
        boolean hadSavedPoints = !saved.getPlayerBedData().isEmpty();
        boolean primaryChanged = saved.normalizePrimarySelection();
        Set<String> existing = new HashSet<>();
        for (String uuid : saved.getPlayerBedData().keySet()) {
            existing.add(uuid.toLowerCase(Locale.ROOT));
        }
        Set<String> processed = previouslyImportedPoints(playerId);
        Set<String> completed = new HashSet<>();
        Map<String, BedData> additions = new LinkedHashMap<>();
        boolean needsRepair = legacy.malformed();
        for (var entry : legacy.valid().getPlayerBedData().entrySet()) {
            String id = entry.getKey();
            String canonical = id.toLowerCase(Locale.ROOT);
            if (processed.contains(canonical)) {
                continue;
            }
            if (current.needsRepair(id)) {
                needsRepair = true;
                continue;
            }
            if (existing.add(canonical)) {
                BedData point = entry.getValue();
                if (hadSavedPoints) {
                    point.setPrimary(false);
                }
                additions.put(id, point);
                saved.getPlayerBedData().put(id, point);
            }
            completed.add(canonical);
        }
        primaryChanged |= saved.normalizePrimarySelection();
        try (PreparedStatement statement = connection.prepareStatement(INSERT_POINT)) {
            for (var entry : additions.entrySet()) {
                insertPoint(statement, playerId, entry.getKey(), entry.getValue());
            }
        }
        if (primaryChanged && hadSavedPoints) {
            writePrimarySelection(playerId, saved);
        }

        if (needsRepair) {
            markImportedPoints(playerId, completed);
            return LegacyImportResult.MALFORMED_SOURCE;
        }
        markLegacyImportComplete(playerId.toString());
        if (!processed.isEmpty()) {
            deleteMatchingRows("legacy_player_point_imports", "player_uuid = ?", playerId.toString());
        }
        return LegacyImportResult.IMPORTED;
    }

    private Set<String> previouslyImportedPoints(UUID playerId) throws SQLException {
        Set<String> ids = new HashSet<>();
        try (var statement = connection.prepareStatement(
                "SELECT bed_uuid FROM legacy_player_point_imports WHERE player_uuid = ?")) {
            statement.setString(1, playerId.toString());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getString(1));
                }
            }
        }
        return ids;
    }

    private void markImportedPoints(UUID playerId, Set<String> ids) throws SQLException {
        if (ids.isEmpty()) {
            return;
        }
        try (var statement = connection.prepareStatement(
                "INSERT INTO legacy_player_point_imports (player_uuid, bed_uuid) VALUES (?, ?)")) {
            statement.setString(1, playerId.toString());
            for (String uuid : ids) {
                statement.setString(2, uuid);
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("Could not save legacy point import marker for " + uuid);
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

        if (playerBedsData.normalizePrimarySelection()) {
            try {
                playerBedsData = transaction(() -> normalizeStoredPrimary(playerId));
            } catch (SQLException exception) {
                logSqlWarning("Could not update primary respawn point for " + playerId, exception);
            }
        }

        if (playerBedsData.getPlayerBedData().isEmpty()) {
            return null;
        }

        return playerBedsData;
    }

    synchronized PlayerBedsData readPlayerBeds(UUID playerId) throws SQLException {
        return readPointRows(playerId, null).valid();
    }

    public synchronized Map<UUID, Integer> countValidOwnedPoints(List<UUID> owners) throws SQLException {
        if (owners.isEmpty()) {
            return Map.of();
        }

        // Ownership snapshots reject every spelling of a case-duplicate point UUID.
        String sql = "SELECT player_uuid, " + POINT_COLUMNS + " FROM player_beds WHERE player_uuid IN ("
                + String.join(", ", Collections.nCopies(owners.size(), "?")) + ")"
                + " GROUP BY player_uuid, bed_uuid COLLATE NOCASE HAVING COUNT(*) = 1";
        Map<UUID, Integer> counts = new HashMap<>();
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            for (int index = 0; index < owners.size(); index++) {
                statement.setString(index + 1, owners.get(index).toString());
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString("bed_uuid");
                    if (!PlayerBedsData.isPointUuid(id)) {
                        continue;
                    }
                    try {
                        readPoint(rows);
                    } catch (IllegalArgumentException exception) {
                        continue;
                    }
                    counts.merge(UUID.fromString(rows.getString("player_uuid")), 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private PointRows readPointRows(UUID playerId, String uuid) throws SQLException {
        String sql = uuid == null ? SELECT_OWNED_POINTS : SELECT_OWNED_POINTS + " AND bed_uuid = ? COLLATE NOCASE";
        return readPointRows(playerId, uuid, sql);
    }

    private PointRows readPointRows(UUID playerId, String uuid, String sql) throws SQLException {
        PlayerBedsData valid = new PlayerBedsData();
        Set<String> invalid = new HashSet<>();
        Map<String, String> seen = new LinkedHashMap<>();
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, playerId.toString());
            if (uuid != null) {
                statement.setString(2, uuid);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString("bed_uuid");
                    try {
                        if (!PlayerBedsData.isPointUuid(id)) {
                            throw new IllegalArgumentException("Invalid point UUID");
                        }
                        String previous = seen.putIfAbsent(id.toLowerCase(Locale.ROOT), id);
                        if (previous != null) {
                            valid.getPlayerBedData().remove(previous);
                            invalid.add(previous);
                            throw new IllegalArgumentException("Duplicate point UUID");
                        }
                        valid.getPlayerBedData().put(id, readPoint(rows));
                    } catch (IllegalArgumentException exception) {
                        invalid.add(id);
                        plugin.getLogger().fine("Ignored malformed saved point " + id + " for " + playerId
                                + ": " + exception.getMessage());
                    }
                }
            }
        }
        return new PointRows(valid, invalid);
    }

    private BedData readPoint(ResultSet result) throws SQLException {
        String storedType = result.getString("respawn_point_type");
        if (storedType == null) {
            throw new IllegalArgumentException("Missing point type");
        }
        BedData.RespawnPointType type = BedData.RespawnPointType.valueOf(storedType.toUpperCase(Locale.ROOT));
        BedData point = new BedData(type, result.getString("bed_name"), readMaterial(result.getString("bed_material")),
                result.getString("bed_coords"), result.getString("bed_spawn_coords"), result.getString("bed_world"),
                result.getLong("bed_cooldown"), result.getInt("is_primary") == 1, result.getString("shared_by_name"));
        point.validateForStorage();
        return point;
    }

    private static Material readMaterial(String value) {
        if (value == null) {
            return null;
        }
        String name = value.toLowerCase(Locale.ROOT);
        if (name.startsWith("minecraft:")) {
            name = name.substring("minecraft:".length());
        }
        return Material.getMaterial(name.toUpperCase(Locale.ROOT));
    }

    private record PointRows(PlayerBedsData valid, Set<String> invalid) {
        boolean owns(String uuid) {
            return valid.getPlayerBedData().keySet().stream().anyMatch(uuid::equalsIgnoreCase);
        }

        boolean needsRepair(String uuid) {
            return invalid.stream().anyMatch(uuid::equalsIgnoreCase);
        }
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

    public synchronized boolean updateRespawnCooldown(UUID playerId, String pointUuid, long cooldownUntil) {
        try {
            writeRespawnCooldown(database(), playerId, pointUuid, cooldownUntil);
            return true;
        } catch (SQLException | RuntimeException exception) {
            logSqlWarning("Could not save respawn cooldown for " + playerId + " at " + pointUuid, exception);
            return false;
        }
    }

    private static void writeRespawnCooldown(Connection db, UUID playerId, String pointUuid, long cooldownUntil)
            throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(
                "UPDATE player_beds SET bed_cooldown = MAX(bed_cooldown, ?) WHERE player_uuid = ? AND bed_uuid = ?")) {
            statement.setLong(1, cooldownUntil);
            statement.setString(2, playerId.toString());
            statement.setString(3, pointUuid);
            statement.executeUpdate();
        }
    }

    public synchronized BedBlockStore.StrawBedUses readStrawBedUses(String uuid) throws SQLException {
        return BedBlockStore.readStrawBedUses(database(), uuid, strawBedMode());
    }

    BedBlockStore.StrawBedMode strawBedMode() {
        return BedBlockStore.StrawBedMode.from(plugin.getConfig());
    }

    public synchronized void applyStrawBedMode(ConfigurationSection config) throws SQLException {
        transaction(() -> {
            BedBlockStore.applyStrawBedMode(connection, config);
            return null;
        });
    }

    synchronized BedBlockStore.StrawBedUses completeStrawBedUse(String uuid, BedBlockStore.StrawBedMode mode,
            boolean sleep, UUID playerId, long cooldownUntil) throws SQLException {
        return transaction(() -> {
            var uses = BedBlockStore.spendStrawBedUse(connection, uuid, mode, sleep, playerId);
            if (uses == null) {
                throw new SQLException("Reserved Straw Bed use was unavailable for " + uuid);
            }
            if (!sleep && cooldownUntil > 0) {
                writeRespawnCooldown(connection, playerId, uuid, cooldownUntil);
            }
            return uses;
        });
    }

    enum RegistrationStatus {
        REGISTERED,
        ALREADY_OWNED,
        LEGACY_PENDING,
        AT_LIMIT,
        EXCLUSIVE_OWNER
    }

    synchronized RegistrationStatus registerRespawnPoint(Player player, Block point, BedData.RespawnPointType type)
            throws SQLException {
        UUID playerId = player.getUniqueId();
        boolean anchor = type == BedData.RespawnPointType.ANCHOR;
        boolean straw = type == BedData.RespawnPointType.STRAW_BED;
        return transaction(() -> {
            PointRows current = readPointRows(playerId, null);
            PlayerBedsData savedPoints = current.valid();
            String existingId = BedsUtils.readRespawnPointUuid(connection, point, anchor);
            checkRespawnPointBinding(point, anchor, existingId);
            if (straw && existingId != null && BedBlockStore.readStrawBedUses(connection, existingId, strawBedMode()) == null) {
                throw new SQLException("Straw Bed registry requires reconciliation at " + point.getLocation());
            }
            if (existingId != null && current.owns(existingId)) {
                return RegistrationStatus.ALREADY_OWNED;
            }
            if (existingId != null && current.needsRepair(existingId)) {
                throw new SQLException("Saved point " + existingId + " requires repair");
            }
            if (savedPoints.getPlayerBedData().isEmpty() && hasPendingLegacyBeds(player)) {
                return RegistrationStatus.LEGACY_PENDING;
            }
            if (PlayerUtils.getPlayerBedsCount(player, savedPoints, straw) >= BedsUtils.getRegistrationLimit(player, type)) {
                return RegistrationStatus.AT_LIMIT;
            }
            if (existingId != null && plugin.getConfig().getBoolean("exclusive-bed")
                    && hasOwnerOtherThan(existingId, playerId)) {
                return RegistrationStatus.EXCLUSIVE_OWNER;
            }

            String uuid = existingId == null ? UUID.randomUUID().toString() : existingId;
            savedPoints.setNewRespawnPoint(player, point, uuid, type);
            savedPoints.validateForStorage();
            if (existingId == null) {
                BedsUtils.bindRespawnPointUuid(connection, point, anchor, uuid);
                if (straw) {
                    BedBlockStore.initializeStrawBed(connection, uuid, plugin.getConfig());
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(INSERT_POINT)) {
                insertPoint(statement, playerId, uuid, savedPoints.getPlayerBedData().get(uuid));
            }
            writePrimarySelection(playerId, savedPoints);
            return RegistrationStatus.REGISTERED;
        });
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
        PointRows current = readPointRows(playerId, null);
        if (playerBedsData == null || playerBedsData.getPlayerBedData().isEmpty()) {
            deleteValidPoints(playerId, current.valid());
            return;
        }
        playerBedsData.normalizePrimarySelection();
        try (PreparedStatement statement = connection.prepareStatement(INSERT_POINT)) {
            int expectedRows = 0;
            for (var entry : playerBedsData.getPlayerBedData().entrySet()) {
                if (current.needsRepair(entry.getKey())) {
                    throw new SQLException("Saved point " + entry.getKey() + " requires repair");
                }
                bindPoint(statement, playerId, entry.getKey(), entry.getValue());
                statement.addBatch();
                expectedRows++;
            }
            deleteValidPoints(playerId, current.valid());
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

    private void deleteValidPoints(UUID playerId, PlayerBedsData points) throws SQLException {
        for (String uuid : points.getPlayerBedData().keySet()) {
            deletePoint(playerId, uuid);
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
        return PlayerBedsData.isPointUuid(uuid)
                ? readPointRows(playerId, uuid).valid().getPlayerBedData().get(uuid) : null;
    }

    public record PointRename(BedData point, String oldName) {}

    public synchronized PointRename renameOwnedPoint(UUID playerId, String uuid, String name) throws SQLException {
        return transaction(() -> {
            BedData point = readOwnedPoint(playerId, uuid);
            if (point == null) {
                return null;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE player_beds SET bed_name = ? WHERE player_uuid = ? AND bed_uuid = ?")) {
                statement.setString(1, name);
                statement.setString(2, playerId.toString());
                statement.setString(3, uuid);
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("Could not rename point " + uuid + " for " + playerId);
                }
            }
            String oldName = point.getBedName();
            point.setBedName(name);
            return new PointRename(point, oldName);
        });
    }

    public synchronized boolean setPrimaryPoint(UUID playerId, String uuid) throws SQLException {
        return transaction(() -> {
            PlayerBedsData points = readPlayerBeds(playerId);
            if (!points.hasBed(uuid)) {
                return false;
            }
            updatePrimaryFlags(playerId, points, uuid);
            return true;
        });
    }

    public synchronized String readPrimaryPointId(UUID playerId) throws SQLException {
        String sql = SELECT_OWNED_POINTS + """
                 AND is_primary = 1 AND NOT EXISTS (
                    SELECT 1 FROM player_beds AS other WHERE other.player_uuid = player_beds.player_uuid
                    AND other.bed_uuid = player_beds.bed_uuid COLLATE NOCASE
                    AND other.bed_uuid != player_beds.bed_uuid
                )
                """;
        PlayerBedsData primaries = readPointRows(playerId, null, sql).valid();
        if (primaries.getPlayerBedData().size() == 1) {
            return primaries.primaryPointId();
        }
        return transaction(() -> normalizeStoredPrimary(playerId).primaryPointId());
    }

    private PlayerBedsData normalizeStoredPrimary(UUID playerId) throws SQLException {
        PlayerBedsData points = readPlayerBeds(playerId);
        updatePrimaryFlags(playerId, points, points.primaryPointId());
        return points;
    }

    private void updatePrimaryFlags(UUID playerId, PlayerBedsData points, String selectedId) throws SQLException {
        if (selectedId == null) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_PRIMARY_FLAG)) {
            statement.setString(2, playerId.toString());
            for (var entry : points.getPlayerBedData().entrySet()) {
                boolean primary = selectedId.equals(entry.getKey());
                if (entry.getValue().isPrimary() == primary) {
                    continue;
                }
                bindPrimaryFlag(statement, entry.getKey(), primary);
                if (statement.executeUpdate() != 1) {
                    throw new SQLException("Could not update primary flag for " + entry.getKey() + " for " + playerId);
                }
                entry.getValue().setPrimary(primary);
            }
        }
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
                if (!removed.isStrawBed()) {
                    clearRegistryUuid(uuid, removed.isRespawnAnchor());
                }
            }
            return removed;
        });
    }

    public synchronized Map<UUID, BedData> removeDestroyedPoint(String uuid, boolean anchor) throws SQLException {
        return transaction(() -> {
            Map<UUID, BedData> removed = removeDestroyedOwnership(uuid, anchor);
            clearRegistryUuid(uuid, anchor);
            return removed;
        });
    }

    public record DestroyedPoint(RespawnPointPosition position, String uuid) {
        public static DestroyedPoint at(Block block, boolean anchor, String uuid) {
            return new DestroyedPoint(RespawnPointPosition.of(block, anchor), uuid);
        }
    }

    public synchronized DestroyedPoint captureDestroyedPoint(Block block, boolean anchor) {
        var position = RespawnPointPosition.of(block, anchor);
        try {
            String uuid = readRegistryBinding(position);
            return uuid == null ? null : new DestroyedPoint(position, uuid);
        } catch (SQLException exception) {
            logSqlWarning("Could not capture respawn point binding at " + position, exception);
            // A failed read is different from an empty registry position.
            return new DestroyedPoint(position, null);
        }
    }

    synchronized void checkRespawnPointBinding(Block block, boolean anchor, String uuid) throws SQLException {
        var position = RespawnPointPosition.of(block, anchor);
        if (destroyedPoints.blocks(position, uuid) || unresolvedExplosionCaptures.stream()
                .anyMatch(point -> point.position().sameRegistryPosition(position))) {
            throw new SQLException("Respawn point binding is awaiting destruction cleanup");
        }
    }

    public synchronized void holdUnresolvedExplosionCaptures(Collection<DestroyedPoint> captures) {
        unresolvedExplosionCaptures.addAll(captures);
    }

    public synchronized void releaseUnresolvedExplosionCaptures(Collection<DestroyedPoint> captures) {
        captures.forEach(unresolvedExplosionCaptures::remove);
    }

    public synchronized void recordDestroyedPoints(Collection<DestroyedPoint> points) {
        destroyedPoints.addAll(points);
        saveDestroyedPointJournal();
    }

    public record DestructionResult(List<DestroyedPoint> bindings, Map<UUID, List<PendingMessage>> notices) {
    }

    public Map<UUID, List<PendingMessage>> retryDestroyedPoints() {
        return retryDestroyedPointsWithBindings().notices();
    }

    public synchronized DestructionResult retryDestroyedPointsWithBindings() {
        saveDestroyedPointJournal();
        List<DestroyedPoint> committedBindings = new ArrayList<>();
        Map<UUID, List<PendingMessage>> committedNotices = new LinkedHashMap<>();
        for (DestroyedPoint captured : destroyedPoints.snapshot()) {
            try {
                DestroyedPoint point = resolveDestroyedPoint(captured);
                if (point != null) {
                    removeDestroyedPoint(point).forEach((owner, notice) ->
                            committedNotices.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(notice));
                    destroyedPoints.remove(point);
                    committedBindings.add(point);
                }
            } catch (SQLException | IOException | RuntimeException exception) {
                logSqlWarning("Could not reconcile destroyed respawn point " + captured, exception);
            }
        }
        saveDestroyedPointJournal();
        return new DestructionResult(committedBindings, committedNotices);
    }

    private DestroyedPoint resolveDestroyedPoint(DestroyedPoint captured) throws SQLException, IOException {
        if (captured.uuid() != null) {
            return captured;
        }
        // Registration is blocked at an unresolved position. Save the identity before any destructive write,
        // so a crash after commit can only replay this UUID, even if the position has since been registered again.
        String uuid = readRegistryBinding(captured.position());
        DestroyedPoint resolved = uuid == null ? null : new DestroyedPoint(captured.position(), uuid);
        destroyedPoints.resolve(captured, resolved);
        return resolved;
    }

    private String readRegistryBinding(RespawnPointPosition position) throws SQLException {
        return position.anchor() ? RespawnAnchorStore.readAnchorUuid(database(), position.anchorLocationKey())
                : BedBlockStore.readUuid(database(), position);
    }

    private void saveDestroyedPointJournal() {
        try {
            destroyedPoints.save();
        } catch (IOException | SecurityException exception) {
            logSqlWarning("Could not save destroyed respawn point journal", exception);
        }
    }

    private Map<UUID, PendingMessage> removeDestroyedPoint(DestroyedPoint point) throws SQLException {
        return transaction(() -> {
            RespawnPointPosition position = point.position();
            String uuid = point.uuid();
            Map<UUID, BedData> removed = removeDestroyedOwnership(uuid, position.anchor());
            if (position.anchor()) {
                deleteMatchingRows("respawn_anchors", "location_key = ? AND anchor_uuid = ? COLLATE NOCASE",
                        position.anchorLocationKey(), uuid);
            } else {
                deleteMatchingRows("bed_blocks", "world_key = ? AND x = ? AND y = ? AND z = ? AND bed_uuid = ? COLLATE NOCASE",
                        position.world(), Integer.toString(position.x()), Integer.toString(position.y()),
                        Integer.toString(position.z()), uuid);
            }
            // An active connection acknowledges its own row after sending, just like login delivery.
            Map<UUID, PendingMessage> notices = new LinkedHashMap<>();
            for (var entry : removed.entrySet()) {
                String message = buildDestroyedMessage(entry.getValue(), position);
                notices.put(entry.getKey(), insertPendingMessage(entry.getKey(), message));
            }
            return notices;
        });
    }

    private Map<UUID, BedData> removeDestroyedOwnership(String uuid, boolean anchor) throws SQLException {
        Map<UUID, BedData> removed = new LinkedHashMap<>();
        for (UUID owner : readOwners(uuid, "SELECT player_uuid FROM player_beds WHERE bed_uuid = ? COLLATE NOCASE")) {
            PlayerBedsData points = readPlayerBeds(owner);
            String storedId = points.getPlayerBedData().keySet().stream().filter(uuid::equalsIgnoreCase)
                    .findFirst().orElse(null);
            BedData point = points.getPlayerBedData().get(storedId);
            if (point != null && point.isRespawnAnchor() == anchor) {
                removed.put(owner, removeOwnership(owner, points, storedId));
            }
        }
        deleteInvites("bed_uuid = ? COLLATE NOCASE", uuid);
        return removed;
    }

    private String buildDestroyedMessage(BedData point, RespawnPointPosition position) {
        boolean anchor = point.isRespawnAnchor();
        if (point.hasCustomName()) {
            return ChatColor.RED + plugin.message(anchor ? "anchor-destroyed-message" : "bed-destroyed-message",
                    anchor ? "Your saved respawn anchor {1} was destroyed and removed."
                            : "Your saved bed {1} was destroyed and removed.")
                    .replace("{1}", point.getBedName());
        }
        return ChatColor.RED + plugin.message(anchor ? "anchor-destroyed-message-location" : "bed-destroyed-message-location",
                anchor ? "Your saved respawn anchor at {1} in {2} was destroyed and removed."
                        : "Your saved bed at {1} in {2} was destroyed and removed.")
                .replace("{1}", position.formatCoords())
                .replace("{2}", position.worldName());
    }

    private BedData removeOwnership(UUID playerId, String uuid) throws SQLException {
        return removeOwnership(playerId, readPlayerBeds(playerId), uuid);
    }

    private BedData removeOwnership(UUID playerId, PlayerBedsData points, String uuid) throws SQLException {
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
        try (PreparedStatement statement = connection.prepareStatement(UPDATE_PRIMARY_FLAG)) {
            statement.setString(2, playerId.toString());
            for (var entry : points.getPlayerBedData().entrySet()) {
                bindPrimaryFlag(statement, entry.getKey(), entry.getValue().isPrimary());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void bindPrimaryFlag(PreparedStatement statement, String uuid, boolean primary) throws SQLException {
        int value = primary ? 1 : 0;
        statement.setInt(1, value);
        statement.setString(3, uuid);
        statement.setInt(4, value);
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
        POINT_MISSING,
        POINT_UNVERIFIABLE,
        ALREADY_OWNED,
        INVITE_UNAVAILABLE,
        POLICY_CHANGED,
        RECIPIENT_FULL
    }

    public synchronized OwnershipChange acceptShareInvite(ShareInvite invite, UUID recipient, String sharedByName,
            int recipientLimit) throws SQLException {
        return transaction(() -> {
            ShareInvite saved = readShareInvite(invite.inviteId());
            if (!invite.equals(saved) || !recipient.equals(saved.targetId())
                    || saved.isExpired(System.currentTimeMillis())) {
                return new OwnershipChange(OwnershipStatus.INVITE_UNAVAILABLE, null);
            }
            if (!plugin.getConfig().getBoolean("bed-sharing")
                    || saved.transferOwnership() != plugin.getConfig().getBoolean("exclusive-bed")) {
                return new OwnershipChange(OwnershipStatus.POLICY_CHANGED, null);
            }
            return changeOwnership(saved.senderId(), recipient, saved.bedUuid(), saved.transferOwnership(),
                    sharedByName, true, recipientLimit);
        });
    }

    public synchronized OwnershipChange grantRespawnPoint(UUID owner, UUID recipient, String uuid, boolean transfer)
            throws SQLException {
        // The admin Give point action explicitly bypasses the recipient's gameplay quota.
        return transaction(() -> {
            if (transfer != plugin.getConfig().getBoolean("exclusive-bed")) {
                return new OwnershipChange(OwnershipStatus.POLICY_CHANGED, null);
            }
            return changeOwnership(owner, recipient, uuid, transfer, null, false, Integer.MAX_VALUE);
        });
    }

    private OwnershipChange changeOwnership(UUID owner, UUID recipient, String uuid, boolean transfer,
            String sharedByName, boolean fromInvite, int recipientLimit) throws SQLException {
        PlayerBedsData source = readPlayerBeds(owner);
        BedData sourcePoint = source.getPlayerBedData().get(uuid);
        if (sourcePoint == null) {
            return new OwnershipChange(OwnershipStatus.SOURCE_MISSING, null);
        }
        switch (BedsUtils.inspectLoadedRespawnPoint(sourcePoint, uuid).presence()) {
            case ABSENT -> {
                return new OwnershipChange(OwnershipStatus.POINT_MISSING, null);
            }
            case UNVERIFIABLE -> {
                return new OwnershipChange(OwnershipStatus.POINT_UNVERIFIABLE, null);
            }
            case PRESENT -> {
            }
        }
        PointRows targetRows = readPointRows(recipient, null);
        PlayerBedsData target = targetRows.valid();
        if (targetRows.owns(uuid)) {
            return new OwnershipChange(OwnershipStatus.ALREADY_OWNED, null);
        }
        if (targetRows.needsRepair(uuid)) {
            return new OwnershipChange(OwnershipStatus.POINT_UNVERIFIABLE, null);
        }
        if (fromInvite) {
            String quotaWorld = plugin.getConfig().getBoolean("link-worlds") ? null : sourcePoint.getBedWorld();
            if (PlayerUtils.countSavedPoints(target, quotaWorld, sourcePoint.isStrawBed()) >= recipientLimit) {
                return new OwnershipChange(OwnershipStatus.RECIPIENT_FULL, null);
            }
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
        return readOwners(bedUuid, "SELECT player_uuid FROM player_beds WHERE bed_uuid = ?");
    }

    private Set<UUID> readOwners(String bedUuid, String sql) throws SQLException {
        Set<UUID> owners = new LinkedHashSet<>();
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, bedUuid);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    UUID owner = parseUuid(resultSet.getString("player_uuid"));
                    if (owner != null) {
                        owners.add(owner);
                    }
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
                if (playerId != null) {
                    playerIds.add(playerId);
                }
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

    private PendingMessage insertPendingMessage(UUID playerId, String message) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO pending_messages (player_uuid, message) VALUES (?, ?) RETURNING id")) {
            statement.setString(1, playerId.toString());
            statement.setString(2, message);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Could not insert pending message for " + playerId);
                }
                return new PendingMessage(rows.getLong("id"), message);
            }
        }
    }

    public record PendingMessage(long id, String message) {
    }

    public synchronized List<PendingMessage> readPendingMessages(UUID playerId) {
        String sql = "SELECT id, message FROM pending_messages WHERE player_uuid = ? ORDER BY id ASC";
        try (PreparedStatement statement = database().prepareStatement(sql)) {
            statement.setString(1, playerId.toString());
            List<PendingMessage> messages = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    messages.add(new PendingMessage(rows.getLong("id"), rows.getString("message")));
                }
            }
            return messages;
        } catch (SQLException exception) {
            logSqlWarning("Could not read pending bed messages for " + playerId, exception);
            return List.of();
        }
    }

    public synchronized boolean acknowledgePendingMessages(UUID playerId, List<Long> messageIds) {
        if (messageIds.isEmpty()) {
            return true;
        }

        try {
            transaction(() -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM pending_messages WHERE player_uuid = ? AND id = ?")) {
                    statement.setString(1, playerId.toString());
                    for (long messageId : messageIds) {
                        statement.setLong(2, messageId);
                        statement.executeUpdate();
                    }
                }
                return null;
            });
            return true;
        } catch (SQLException exception) {
            logSqlWarning("Could not acknowledge pending bed messages for " + playerId, exception);
            return false;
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

    public synchronized boolean deleteShareInvite(UUID inviteId, UUID targetId) throws SQLException {
        try (PreparedStatement statement = database().prepareStatement(
                "DELETE FROM pending_share_invites WHERE invite_uuid = ? AND target_uuid = ? AND expires_at > ?")) {
            statement.setString(1, inviteId.toString());
            statement.setString(2, targetId.toString());
            statement.setLong(3, System.currentTimeMillis());
            return statement.executeUpdate() > 0;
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
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_player_beds_bed_uuid_nocase "
                    + "ON player_beds (bed_uuid COLLATE NOCASE)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_player_beds_player_uuid ON player_beds (player_uuid)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_player_beds_primary ON player_beds (player_uuid, bed_uuid) WHERE is_primary = 1");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_player_beds_identity ON player_beds (player_uuid, bed_uuid COLLATE NOCASE)");
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS pending_messages (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        player_uuid TEXT NOT NULL,
                        message TEXT NOT NULL
                    )
                    """);
            // SQLite orders each player's index entries by rowid, which is the notice ID.
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pending_messages_player_uuid "
                    + "ON pending_messages (player_uuid)");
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
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pending_share_invites_expires_at "
                    + "ON pending_share_invites (expires_at)");
            statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pending_share_invites_bed_uuid_nocase "
                    + "ON pending_share_invites (bed_uuid COLLATE NOCASE)");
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
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS legacy_player_point_imports (
                        player_uuid TEXT NOT NULL,
                        bed_uuid TEXT NOT NULL,
                        PRIMARY KEY (player_uuid, bed_uuid)
                    )
                    """);
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not initialize respawn point database schema", exception);
        }
    }

    synchronized LegacyImportResult migrateLegacyOwnershipYaml() {
        try {
            return LegacyYaml.migrate(database(), plugin.getDataFolder().toPath().resolve("bed-ownership.yml"),
                    LEGACY_YAML_MIGRATED_KEY, this::prepareLegacyOwnership, this::close,
                    plugin.getLogger());
        } catch (SQLException | RuntimeException exception) {
            logSqlWarning("Could not store legacy bed-ownership.yml", exception);
            return LegacyImportResult.STORAGE_FAILED;
        }
    }

    private SqliteTransactions.Work<LegacyImportResult> prepareLegacyOwnership(Map<?, ?> root) {
        LegacyYaml.requireSections(root, "owners", "pending-removals", "pending-messages");
        LegacyYaml.section(root, "owners"); // The legacy reverse index is replaced by the authoritative player rows.
        var removals = readLegacyLists(LegacyYaml.section(root, "pending-removals"), true);
        removals.values().removeIf(Set::isEmpty);
        var messages = readLegacyLists(LegacyYaml.section(root, "pending-messages"), false);
        Set<UUID> missingSources = new HashSet<>();
        // Player import owns its own transaction. Resolve these UUIDs before the YAML transaction starts.
        for (UUID playerId : removals.keySet()) {
            LegacyImportResult result = importLegacyRemovalPlayer(playerId);
            if (result.failed()) {
                plugin.getLogger().warning("Deferred legacy ownership import because player data could not be "
                        + "imported for " + playerId);
                return () -> result;
            }
            if (result == LegacyImportResult.SOURCE_MISSING) {
                missingSources.add(playerId);
            }
        }
        return () -> {
            for (var entry : removals.entrySet()) {
                if (missingSources.contains(entry.getKey())) {
                    // A later restore of the player save must not reintroduce a removed point.
                    Set<String> unrecorded = new HashSet<>(entry.getValue());
                    unrecorded.removeAll(previouslyImportedPoints(entry.getKey()));
                    markImportedPoints(entry.getKey(), unrecorded);
                }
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

    private LegacyImportResult importLegacyRemovalPlayer(UUID playerId) {
        try {
            return importLegacyBeds(plugin.getServer().getOfflinePlayer(playerId));
        } catch (RuntimeException exception) {
            logSqlWarning("Could not resolve legacy player " + playerId, exception);
            return LegacyImportResult.SOURCE_READ_FAILED;
        }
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

    private UUID parseUuid(String value) {
        return PlayerBedsData.isPointUuid(value) ? UUID.fromString(value) : null;
    }

    private ShareInvite mapShareInvite(ResultSet resultSet) throws SQLException {
        UUID inviteId = parseUuid(resultSet.getString("invite_uuid"));
        UUID senderId = parseUuid(resultSet.getString("sender_uuid"));
        UUID targetId = parseUuid(resultSet.getString("target_uuid"));
        String pointId = resultSet.getString("bed_uuid");
        if (inviteId == null || senderId == null || targetId == null || !PlayerBedsData.isPointUuid(pointId)) {
            return null;
        }

        return new ShareInvite(
                inviteId,
                senderId,
                resultSet.getString("sender_name"),
                targetId,
                resultSet.getString("target_name"),
                pointId,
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
