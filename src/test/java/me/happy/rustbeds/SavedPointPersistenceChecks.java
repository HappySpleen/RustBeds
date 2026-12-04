package me.happy.rustbeds;

import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.gui.BedMenuEntry;
import me.happy.rustbeds.gui.BedStatus;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.LegacyImportResult;
import me.happy.rustbeds.utils.PendingSpawn;
import me.happy.rustbeds.utils.PlayerBedStore;
import me.happy.rustbeds.utils.PluginKeys;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class SavedPointPersistenceChecks {
    private final PlayerBedStore store;
    private final Connection observer;
    private final UUID owner = UUID.randomUUID();
    private final String oldUuid = UUID.randomUUID().toString();
    private final PlayerBedsData original = points(oldUuid, point("Original", Material.RED_BED, "1:64:3"));
    private final PlayerBedsData replacement = points(UUID.randomUUID().toString(),
            point("Replacement", Material.BLUE_BED, "4:64:6"));

    private SavedPointPersistenceChecks(PlayerBedStore store, Connection observer) {
        this.store = store;
        this.observer = observer;
        replacement.getPlayerBedData().put(UUID.randomUUID().toString(),
                point("Second replacement", Material.WHITE_BED, "7:64:9"));
    }

    static void run(RustBeds plugin, World world) throws Exception {
        try (Connection observer = DriverManager.getConnection("jdbc:sqlite:"
                + plugin.getDataFolder().toPath().resolve("respawn-points.db"))) {
            var checks = new SavedPointPersistenceChecks(plugin.getPlayerBedStore(), observer);
            require(checks.store.savePlayerBeds(checks.owner, checks.original), "original owner list committed");
            checks.validationAndBindingPrecedeDelete();
            checks.sqlFailurePreservesOriginal();
            checks.runtimeFailureRollsBack();
            checks.malformedImportIsRetryable(world.getPersistentDataContainer());
            checks.mixedStoredRows(plugin, world);
            checks.partiallyValidLegacyData(world.getPersistentDataContainer());
            checks.coordinateEncodings(world);
            require(checks.store.savePlayerBeds(checks.owner, checks.replacement), "replacement can be retried");
            require(countPoints(observer, checks.owner) == 2, "complete replacement committed");
        }
    }

    private void mixedStoredRows(RustBeds plugin, World world) throws Exception {
        UUID playerId = UUID.randomUUID();
        var bed = RegistrationQuotaProbe.placeBed(world, 352);
        String good = UUID.randomUUID().toString();
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), good);
        String unloaded = UUID.randomUUID().toString();
        String repairable = UUID.randomUUID().toString();
        String duplicate = UUID.randomUUID().toString();
        String missingWorld = "unloaded_row_probe";
        RawPoint valid = new RawPoint(good, "bed", "minecraft:red_bed", "352:100:0",
                "352.5:101:0.5:110:-25", world.getName(), 0);
        RawPoint validUnloaded = new RawPoint(unloaded, "BED", "BLUE_BED", "4:64:9", "4.5:65:9.5", missingWorld, 0);
        List<RawPoint> invalid = List.of(
                new RawPoint("1-1-1-1-1", "BED", "RED_BED", "352:100:0", "352:101:0", world.getName(), 1),
                new RawPoint(repairable, "UNKNOWN", "RED_BED", "1:64:3", "1:65:3", world.getName(), 1),
                new RawPoint(UUID.randomUUID().toString(), "ANCHOR", "RED_BED", "1:64:3", "1:65:3", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "fake_bed", "1:64:3", "1:65:3", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "BEDROCK", "1:64:3", "1:65:3", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "RED_BED", "1:NaN:3", "1:65:3", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "RED_BED", "1:64:3", "1:65:3:1e40:0", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "RED_BED", "2147483648:64:3", "1:65:3", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "RED_BED", "1:64:3", "1:65:3:", world.getName(), 0),
                new RawPoint(UUID.randomUUID().toString(), "BED", "RED_BED", "1:64:3", "1:65:3", " ", 0),
                new RawPoint(duplicate, "BED", "RED_BED", "1:64:3", "1:65:3", world.getName(), 0),
                new RawPoint(duplicate.toUpperCase(Locale.ROOT), "BED", "BLUE_BED", "2:64:4", "2:65:4", world.getName(), 0));
        insertRaw(playerId, valid);
        insertRaw(playerId, validUnloaded);
        for (RawPoint row : invalid) {
            insertRaw(playerId, row);
            require(store.readOwnedPoint(playerId, row.id()) == null || row.id().equals(duplicate),
                    "invalid rows cannot be selected directly");
        }
        require(store.readOwnedPoint(playerId, duplicate) == null, "ambiguous aliases are both excluded");
        String chosenPrimary = store.readPrimaryPointId(playerId);
        require(Set.of(good, unloaded).contains(chosenPrimary) && store.readOwnedPoint(playerId, chosenPrimary).isPrimary(),
                "an invalid primary cannot displace a valid point");
        PlayerBedsData visible = store.loadPlayerBeds(playerId);
        require(visible.getPlayerBedData().keySet().equals(Set.of(good, unloaded)), "good SQLite points remain visible");
        BedData goodPoint = store.readOwnedPoint(playerId, good);
        require(goodPoint.getSpawnLocation().equals(new Location(world, 352.5, 101, 0.5, 110F, -25F)),
                "SQLite preserves five-field spawn rotation");
        BedData unloadedPoint = store.readOwnedPoint(playerId, unloaded);
        require(unloadedPoint.getSpawnLocation() == null && "X: 4 Y: 64 Z: 9".equals(unloadedPoint.formatCoords()),
                "well-formed unloaded points preserve coordinates without loading their world");

        var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        Player player = proxy(Player.class, (instance, method, args) -> switch (method.getName()) {
            case "getUniqueId" -> playerId;
            case "getWorld" -> world;
            case "getPersistentDataContainer" -> data;
            default -> throw new UnsupportedOperationException(method.toString());
        });
        var playerMenu = RespawnMenuHandler.class.getDeclaredMethod("getMenuPoints", Player.class);
        playerMenu.setAccessible(true);
        require(((List<?>) playerMenu.invoke(null, player)).size() == 2, "player menus omit malformed point rows");
        var adminMenu = AdminBedsMenuHandler.class.getDeclaredMethod("getOwnerBedEntries", OfflinePlayer.class,
                boolean.class);
        adminMenu.setAccessible(true);
        var entries = (List<?>) adminMenu.invoke(null, player, true);
        require(entries.size() == 2 && entries.stream().map(BedMenuEntry.class::cast).anyMatch(entry ->
                        entry.uuid().equals(unloaded) && entry.status() == BedStatus.UNVERIFIABLE
                                && entry.liveMaterial() == null),
                "admin menus omit malformed rows and retain an unavailable row for the unloaded world");

        visible.getPlayerBedData().get(good).setBedName("Edited valid point");
        require(store.savePlayerBeds(playerId, visible), "editing valid points succeeds with malformed rows present");
        require("Edited valid point".equals(store.readOwnedPoint(playerId, good).getBedName()), "the edit persisted");
        Map<String, RawPoint> rows = readRaw(playerId);
        for (RawPoint row : invalid) {
            require(row.equals(rows.get(row.id())), "malformed row survived the rewrite unchanged: " + row.id());
        }
        try (var statement = observer.prepareStatement("UPDATE player_beds SET respawn_point_type = 'BED' WHERE bed_uuid = ?")) {
            statement.setString(1, repairable);
            statement.executeUpdate();
        }
        require(store.readOwnedPoint(playerId, repairable) != null, "a corrected SQLite row is usable again");
    }

    private void partiallyValidLegacyData(PersistentDataContainer worldData) throws Exception {
        UUID player = UUID.randomUUID();
        var data = worldData.getAdapterContext().newPersistentDataContainer();
        OfflinePlayer legacy = offlinePlayer(player, data);
        String valid = UUID.randomUUID().toString();
        String invalid = UUID.randomUUID().toString();
        var mixed = points(valid, point("Valid legacy point", Material.BLUE_BED, "1:64:3"));
        mixed.getPlayerBedData().put(invalid, point("Invalid legacy point", Material.STONE, "4:64:6"));
        data.set(PluginKeys.beds(), PluginKeys.bedsDataType(), mixed);
        byte[] originalBytes = data.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY);
        require(store.importLegacyBeds(legacy) == LegacyImportResult.MALFORMED_SOURCE && !hasImportMarker(player),
                "mixed legacy data stays eligible for repair");
        require(store.readOwnedPoint(player, valid) != null && store.readOwnedPoint(player, invalid) == null
                        && java.util.Arrays.equals(originalBytes, data.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY)),
                "valid legacy rows import while the original malformed payload is preserved");
        require(store.removePlayerBed(player, valid) != null, "a partially imported valid point can be removed");
        require(store.importLegacyBeds(legacy) == LegacyImportResult.MALFORMED_SOURCE
                        && store.readOwnedPoint(player, valid) == null,
                "retrying a partial import does not resurrect a point");
        mixed.getPlayerBedData().put(invalid, point("Repaired legacy point", Material.WHITE_BED, "4:64:6"));
        data.set(PluginKeys.beds(), PluginKeys.bedsDataType(), mixed);
        require(store.importLegacyBeds(legacy) == LegacyImportResult.IMPORTED && hasImportMarker(player)
                        && store.readOwnedPoint(player, invalid) != null && store.readOwnedPoint(player, valid) == null,
                "repair imports the remaining point without duplicating previously imported identities");
    }

    private void coordinateEncodings(World world) throws Exception {
        var legacy = PendingSpawn.decode(world.getName() + ":-1.25:70:3");
        var rotated = PendingSpawn.decode(world.getName() + ":-1.25:70:3:90:-40");
        require(legacy.resolve().equals(new Location(world, -1.25, 70, 3)), "legacy coordinates default to zero rotation");
        require(rotated.resolve().equals(new Location(world, -1.25, 70, 3, 90, -40))
                        && rotated.equals(PendingSpawn.decode(rotated.encode())),
                "old rotated and versioned pending-spawn encodings agree");
        var blockFormat = AuditLog.class.getDeclaredMethod("formatBlockLocation", String.class);
        var spawnFormat = AuditLog.class.getDeclaredMethod("formatSpawnLocation", String.class, int.class);
        blockFormat.setAccessible(true);
        spawnFormat.setAccessible(true);
        require("-2 70 3".equals(blockFormat.invoke(null, "-1.25:70:3:90:-40"))
                        && "-1.25 70.00 3.00".equals(spawnFormat.invoke(null, "-1.25:70:3", 2)),
                "audit formatting handles old and rotated coordinates with the same parsing rules");
        require(blockFormat.invoke(null, "NaN:70:3") == null
                        && spawnFormat.invoke(null, "-1.25:70:3:90:Infinity", 2) == null,
                "audit formatting omits non-finite coordinates and rotation");
    }

    private void insertRaw(UUID ownerId, RawPoint point) throws SQLException {
        try (var statement = observer.prepareStatement("""
                INSERT INTO player_beds (player_uuid, bed_uuid, respawn_point_type, bed_material, bed_coords,
                    bed_spawn_coords, bed_world, is_primary) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, ownerId.toString());
            statement.setString(2, point.id());
            statement.setString(3, point.type());
            statement.setString(4, point.material());
            statement.setString(5, point.block());
            statement.setString(6, point.spawn());
            statement.setString(7, point.world());
            statement.setInt(8, point.primary());
            statement.executeUpdate();
        }
    }

    private Map<String, RawPoint> readRaw(UUID ownerId) throws SQLException {
        Map<String, RawPoint> raw = new HashMap<>();
        try (var statement = observer.prepareStatement("""
                SELECT bed_uuid, respawn_point_type, bed_material, bed_coords, bed_spawn_coords, bed_world, is_primary
                FROM player_beds WHERE player_uuid = ?
                """)) {
            statement.setString(1, ownerId.toString());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    raw.put(id, new RawPoint(id, rows.getString(2), rows.getString(3), rows.getString(4),
                            rows.getString(5), rows.getString(6), rows.getInt(7)));
                }
            }
        }
        return raw;
    }

    private record RawPoint(String id, String type, String material, String block, String spawn, String world, int primary) {
    }

    private void validationAndBindingPrecedeDelete() throws Exception {
        List<PlayerBedsData> invalidInputs = List.of(
                points(UUID.randomUUID().toString(), point("Missing material", null, "4:64:6")),
                points(UUID.randomUUID().toString(), point("Invalid coordinate", Material.RED_BED, "NaN:64:6")),
                points(UUID.randomUUID().toString(), null),
                points("not-a-uuid", point("Invalid UUID", Material.RED_BED, "4:64:6")));
        for (PlayerBedsData invalid : invalidInputs) {
            try (var jdbc = new JdbcFault(Fault.NONE)) {
                require(!store.savePlayerBeds(owner, invalid), "validation error reported to caller");
                require(!jdbc.deletePrepared, "invalid data rejected before preparing ownership deletion");
                requireOriginal();
            }
        }
        try (var jdbc = new JdbcFault(Fault.BIND)) {
            require(!store.savePlayerBeds(owner, replacement), "binding error reported to caller");
            require(!jdbc.deletePrepared, "all replacement rows bind before preparing ownership deletion");
            require(jdbc.rollbackCalls == 1 && jdbc.restored, "binding failure rolled back before restoring auto-commit");
            requireOriginal();
        }
    }

    private void sqlFailurePreservesOriginal() throws Exception {
        try (var statement = observer.createStatement()) {
            // Let the first replacement row be written and abort the second.
            statement.executeUpdate("""
                    CREATE TRIGGER fail_replacement BEFORE INSERT ON player_beds
                    WHEN EXISTS (SELECT 1 FROM player_beds WHERE player_uuid = NEW.player_uuid)
                    BEGIN SELECT RAISE(ABORT, 'injected replacement failure'); END
                    """);
            try {
                require(!store.savePlayerBeds(owner, replacement), "SQLite failure reported to caller");
                requireOriginal();
            } finally {
                statement.executeUpdate("DROP TRIGGER fail_replacement");
            }
        }
    }

    private void runtimeFailureRollsBack() throws Exception {
        try (var jdbc = new JdbcFault(Fault.EXECUTE)) {
            require(!store.savePlayerBeds(owner, replacement), "runtime exception after DML reported as failure");
            require(jdbc.affectedRows == 2, "runtime fault happened after deletion and both inserts");
            require(jdbc.rollbackCalls == 1 && jdbc.restored, "runtime failure rolled back before restoring auto-commit");
            requireOriginal();
        }
        try (var jdbc = new JdbcFault(Fault.ROLLBACK)) {
            require(!store.savePlayerBeds(owner, replacement), "rollback failure reported to caller");
            require(jdbc.rollbackCalls == 1 && !jdbc.restored, "failed rollback did not re-enable auto-commit");
            require(jdbc.originalConnection.isClosed(), "uncertain connection was discarded");
            requireOriginal();
        }
        require(store.readOwnedPoint(owner, oldUuid) != null, "store reopened a clean connection");
    }

    private void malformedImportIsRetryable(PersistentDataContainer data) throws Exception {
        String legacyUuid = UUID.randomUUID().toString();
        OfflinePlayer existing = offlinePlayer(owner, data);
        UUID freshId = UUID.randomUUID();
        OfflinePlayer fresh = offlinePlayer(freshId, data);
        try {
            PlayerBedsData corrupt = points(legacyUuid, point("Malformed", null, "4:64:6"));
            data.set(PluginKeys.beds(), PluginKeys.bedsDataType(), corrupt);
            require(store.importLegacyBeds(existing) == LegacyImportResult.MALFORMED_SOURCE,
                    "malformed serialized row is an import error");
            require(store.importLegacyBeds(fresh) == LegacyImportResult.MALFORMED_SOURCE,
                    "malformed serialized data cannot seed an empty owner list");
            requireOriginal();
            require(countPoints(observer, freshId) == 0 && !hasImportMarker(freshId) && !hasImportMarker(owner),
                    "failed imports leave no imported rows or completion marker");
            require(data.has(PluginKeys.beds()), "failed import preserves the source payload");

            data.set(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY, new byte[] {1, 2, 3});
            require(store.importLegacyBeds(fresh) == LegacyImportResult.MALFORMED_SOURCE && !hasImportMarker(freshId),
                    "invalid stream reports failure");
            // Older records have no point type or primary flag. Their world can be unloaded during import.
            data.set(PluginKeys.beds(), PluginKeys.bedsDataType(), points(legacyUuid,
                    new BedData(null, null, Material.GREEN_BED, "4:64:6", "4.5:64:6.5",
                            "unloaded_legacy_world", 0L, false)));
            require(store.importLegacyBeds(fresh) == LegacyImportResult.IMPORTED && hasImportMarker(freshId),
                    "repaired legacy payload is imported");
            BedData imported = store.readOwnedPoint(freshId, legacyUuid);
            require(imported.getRespawnPointType() == BedData.RespawnPointType.BED && imported.isPrimary(),
                    "valid older row keeps its default type and receives a primary selection");
            data.set(PluginKeys.beds(), PluginKeys.bedsDataType(),
                    points(oldUuid, point("Older duplicate", Material.BLUE_BED, "4:64:6")));
            require(store.importLegacyBeds(existing) == LegacyImportResult.IMPORTED && hasImportMarker(owner),
                    "corrected payload resolves import error");
            requireOriginal();
        } finally {
            data.remove(PluginKeys.beds());
        }
    }

    private void requireOriginal() throws SQLException {
        try (var statement = observer.prepareStatement("""
                SELECT bed_uuid, bed_name, bed_material, bed_coords, bed_cooldown, is_primary
                FROM player_beds WHERE player_uuid = ?
                """)) {
            statement.setString(1, owner.toString());
            try (var rows = statement.executeQuery()) {
                require(rows.next(), "original row survived");
                require(oldUuid.equals(rows.getString(1)) && "Original".equals(rows.getString(2))
                        && "RED_BED".equals(rows.getString(3)) && "1:64:3".equals(rows.getString(4))
                        && rows.getLong(5) == 42L && rows.getInt(6) == 1, "original metadata survived");
                require(!rows.next(), "no partial replacement was committed");
            }
        }
    }

    private boolean hasImportMarker(UUID player) throws SQLException {
        try (var statement = observer.prepareStatement("SELECT 1 FROM legacy_player_imports WHERE player_uuid = ?")) {
            statement.setString(1, player.toString());
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static int countPoints(Connection connection, UUID player) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT COUNT(*) FROM player_beds WHERE player_uuid = ?")) {
            statement.setString(1, player.toString());
            try (var rows = statement.executeQuery()) {
                require(rows.next(), "ownership count returned");
                return rows.getInt(1);
            }
        }
    }

    private static PlayerBedsData points(String uuid, BedData point) {
        var data = new PlayerBedsData();
        data.getPlayerBedData().put(uuid, point);
        return data;
    }

    private static BedData point(String name, Material material, String coords) {
        return new BedData(BedData.RespawnPointType.BED, name, material, coords, "1:64:3", "world", 42L, true);
    }

    private static OfflinePlayer offlinePlayer(UUID id, PersistentDataContainer data) {
        return proxy(OfflinePlayer.class, (instance, method, args) -> switch (method.getName()) {
            case "getUniqueId" -> id;
            case "getPersistentDataContainer" -> data;
            default -> throw new UnsupportedOperationException(method.toString());
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(SavedPointPersistenceChecks.class.getClassLoader(),
                new Class<?>[] {type}, handler));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private enum Fault {
        NONE, BIND, EXECUTE, ROLLBACK
    }

    private final class JdbcFault implements AutoCloseable {
        private final Field field = PlayerBedStore.class.getDeclaredField("connection");
        private final Connection originalConnection;
        private final Connection proxyConnection;
        private final Fault fault;
        private boolean deletePrepared;
        private boolean restored;
        private int rollbackCalls;
        private int affectedRows;

        JdbcFault(Fault fault) throws ReflectiveOperationException {
            this.fault = fault;
            field.setAccessible(true);
            originalConnection = (Connection) field.get(store);
            proxyConnection = proxy(Connection.class, this::interceptConnection);
            field.set(store, proxyConnection);
        }

        private Object interceptConnection(Object ignored, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "prepareStatement" -> {
                    String sql = (String) args[0];
                    deletePrepared |= sql.startsWith("DELETE FROM player_beds");
                    Object statement = invoke(originalConnection, method, args);
                    if (sql.startsWith("INSERT INTO player_beds")) {
                        return proxy(PreparedStatement.class,
                                (unused, call, input) -> interceptInsert(statement, call, input));
                    }
                    return statement;
                }
                case "rollback" -> {
                    rollbackCalls++;
                    if (fault == Fault.ROLLBACK) {
                        throw new SQLException("injected rollback failure");
                    }
                }
                case "setAutoCommit" -> restored |= Boolean.TRUE.equals(args[0]);
                default -> { }
            }
            return invoke(originalConnection, method, args);
        }

        private Object interceptInsert(Object statement, Method method, Object[] args) throws Throwable {
            if (fault == Fault.BIND && method.getName().equals("addBatch")) {
                throw new SQLException("injected binding failure");
            }
            if ((fault == Fault.EXECUTE || fault == Fault.ROLLBACK) && method.getName().equals("executeBatch")) {
                require(countPoints(originalConnection, owner) == 0, "old rows deleted inside the test transaction");
                affectedRows = ((int[]) invoke(statement, method, args)).length;
                throw new IllegalStateException("injected runtime failure after writes");
            }
            return invoke(statement, method, args);
        }

        @Override
        public void close() throws IllegalAccessException {
            if (field.get(store) == proxyConnection) {
                field.set(store, originalConnection);
            }
        }
    }
}
