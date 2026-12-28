package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import org.bukkit.Location;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public class RespawnAnchorStore implements AutoCloseable {
    private static final String DATABASE_FILE_NAME = "respawn-points.db";
    private static final String LEGACY_YAML_MIGRATED_KEY = "legacy-respawn-anchor-yaml-migrated";
    private static final Pattern LOCATION_KEY = Pattern.compile("(.+);([+-]?[0-9]+);([+-]?[0-9]+);([+-]?[0-9]+)");

    private final RustBeds plugin;
    private final File databaseFile;
    private final Path legacyDataFile;

    private Connection connection;

    public RespawnAnchorStore(RustBeds plugin) {
        this.plugin = plugin;
        this.databaseFile = new File(plugin.getDataFolder(), DATABASE_FILE_NAME);
        this.legacyDataFile = plugin.getDataFolder().toPath().resolve("respawn-anchor-registry.yml");
        reload();
    }

    public synchronized void reload() {
        ensureConnection();
        initializeSchema();
        migrateLegacyYaml();
    }

    synchronized String readAnchorUuid(Location location) throws SQLException {
        return readAnchorUuid(registryConnection(), location);
    }

    static String readAnchorUuid(Connection db, Location location) throws SQLException {
        return readAnchorUuid(db, toLocationKey(location));
    }

    static String readAnchorUuid(Connection db, String locationKey) throws SQLException {
        String sql = "SELECT anchor_uuid FROM respawn_anchors WHERE location_key = ?";
        try (PreparedStatement statement = db.prepareStatement(sql)) {
            statement.setString(1, locationKey);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString("anchor_uuid") : null;
            }
        }
    }

    static void bind(Connection db, Location location, String uuid) throws SQLException {
        String locationKey = toLocationKey(location);
        if (locationKey == null) {
            throw new SQLException("Missing anchor location");
        }
        insertBinding(db, uuid, locationKey);
    }

    private Connection registryConnection() throws SQLException {
        if (connection == null) {
            throw new SQLException("Respawn anchor registry is closed");
        }
        return connection;
    }

    private static String toLocationKey(Location location) {
        if (location == null || location.getWorld() == null) {
            return null;
        }

        return location.getWorld().getName()
                + ";" + location.getBlockX()
                + ";" + location.getBlockY()
                + ";" + location.getBlockZ();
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
            plugin.getLogger().warning("Could not close respawn anchor database: " + exception.getMessage());
        }
    }

    private void ensureConnection() {
        try {
            if (connection != null && !connection.isClosed()) {
                return;
            }

            File parent = databaseFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }

            connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.getAbsolutePath());
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not open respawn anchor database", exception);
        }
    }

    private void initializeSchema() {
        try {
            SqliteTransactions.run(connection, () -> {
                initializeSchema(connection);
                return null;
            }, this::close, plugin.getLogger());
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not initialize respawn anchor schema", exception);
        }
    }

    private static void initializeSchema(Connection db) throws SQLException {
        try (Statement statement = db.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS respawn_anchors (
                        anchor_uuid TEXT PRIMARY KEY,
                        location_key TEXT NOT NULL UNIQUE
                    )
                    """);
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS meta (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    )
                    """);
            boolean namedIndex = false;
            boolean equivalentNamedIndex = false;
            boolean constraintIndex = false;
            boolean uniqueLocations = false;
            try (ResultSet indexes = statement.executeQuery("""
                    SELECT i.origin, i.name = 'idx_respawn_anchors_location_key' COLLATE NOCASE AS named,
                           i."unique" = 1 AND i.partial = 0 AND COUNT(*) = 1
                               AND MAX(col.name = 'location_key' COLLATE NOCASE
                                   AND col.coll = 'BINARY' COLLATE NOCASE) = 1 AS equivalent
                    FROM pragma_index_list('respawn_anchors', 'main') AS i
                    LEFT JOIN pragma_index_xinfo(i.name, 'main') AS col ON col."key" = 1
                    GROUP BY i.name, i.origin, i."unique", i.partial
                    """)) {
                while (indexes.next()) {
                    boolean named = indexes.getBoolean("named");
                    boolean equivalent = indexes.getBoolean("equivalent");
                    String origin = indexes.getString("origin");
                    namedIndex |= named;
                    equivalentNamedIndex |= named && equivalent && "c".equals(origin);
                    constraintIndex |= equivalent && ("u".equals(origin) || "pk".equals(origin));
                    uniqueLocations |= equivalent;
                }
            }
            if (equivalentNamedIndex && constraintIndex) {
                statement.executeUpdate("DROP INDEX main.idx_respawn_anchors_location_key");
            } else if (!uniqueLocations) {
                // Preserve a legacy index that covers only part of the table or uses different keys.
                String indexName = namedIndex ? "idx_respawn_anchors_location_key_full"
                        : "idx_respawn_anchors_location_key";
                try {
                    statement.executeUpdate("""
                            CREATE UNIQUE INDEX main.%s
                            ON respawn_anchors (location_key COLLATE BINARY)
                            """.formatted(indexName));
                } catch (SQLException exception) {
                    throw new SQLException("Could not restore unique respawn anchor locations "
                            + "(" + indexName + "): " + exception.getMessage(),
                            exception.getSQLState(), exception.getErrorCode(), exception);
                }
            }
        }
    }

    synchronized LegacyImportResult migrateLegacyYaml() {
        try {
            ensureConnection();
            return LegacyYaml.migrate(registryConnection(), legacyDataFile, LEGACY_YAML_MIGRATED_KEY,
                    this::prepareLegacyAnchors, this::close, plugin.getLogger());
        } catch (SQLException | RuntimeException exception) {
            plugin.getLogger().warning("Could not store legacy " + legacyDataFile.getFileName() + ": "
                    + exception.getMessage());
            return LegacyImportResult.STORAGE_FAILED;
        }
    }

    private SqliteTransactions.Work<LegacyImportResult> prepareLegacyAnchors(Map<?, ?> root) {
        LegacyYaml.requireSections(root, "uuids", "locations");
        Map<?, ?> source = LegacyYaml.section(root, "uuids");
        if (!LegacyYaml.section(root, "locations").isEmpty() && source.isEmpty()) {
            throw new IllegalArgumentException("Anchor locations exist without UUID mappings");
        }
        Map<String, AnchorBinding> bindings = new LinkedHashMap<>();
        Map<String, String> locationOwners = new HashMap<>();
        for (var entry : source.entrySet()) {
            String uuid = LegacyYaml.uuid(entry.getKey(), "anchor UUID");
            String id = uuid.toLowerCase(Locale.ROOT);
            String location = canonicalLocationKey(LegacyYaml.text(entry.getValue(), "anchor location"));
            AnchorBinding previous = bindings.putIfAbsent(id, new AnchorBinding(uuid, location));
            String locationOwner = locationOwners.putIfAbsent(location, id);
            if ((previous != null && !previous.locationKey().equals(location))
                    || (locationOwner != null && !locationOwner.equals(id))) {
                throw new IllegalArgumentException("Conflicting legacy anchor mapping for " + uuid + " at " + location);
            }
        }
        return () -> {
            for (AnchorBinding binding : bindings.values()) {
                importAnchor(binding);
            }
            return LegacyImportResult.IMPORTED;
        };
    }

    private void importAnchor(AnchorBinding binding) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT anchor_uuid, location_key FROM respawn_anchors
                WHERE anchor_uuid = ? COLLATE NOCASE OR location_key = ?
                """)) {
            statement.setString(1, binding.uuid());
            statement.setString(2, binding.locationKey());
            boolean found = false;
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (!binding.uuid().equalsIgnoreCase(rows.getString("anchor_uuid"))
                            || !binding.locationKey().equals(rows.getString("location_key"))) {
                        throw new LegacyYaml.ConflictingMapping("Legacy anchor mapping conflicts with the registry for "
                                + binding.uuid() + " at " + binding.locationKey());
                    }
                    found = true;
                }
            }
            if (found) {
                return;
            }
        }
        insertBinding(connection, binding.uuid(), binding.locationKey());
    }

    private static void insertBinding(Connection db, String uuid, String locationKey) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement(
                "INSERT INTO respawn_anchors (anchor_uuid, location_key) VALUES (?, ?)")) {
            statement.setString(1, uuid);
            statement.setString(2, locationKey);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not bind anchor UUID " + uuid);
            }
        }
    }

    private static String canonicalLocationKey(String location) {
        var parts = LOCATION_KEY.matcher(location);
        if (!parts.matches() || parts.group(1).isBlank()) {
            throw new IllegalArgumentException("Expected an anchor location in world;x;y;z form");
        }
        return parts.group(1) + ";" + Integer.parseInt(parts.group(2)) + ";" + Integer.parseInt(parts.group(3))
                + ";" + Integer.parseInt(parts.group(4));
    }

    private record AnchorBinding(String uuid, String locationKey) {
    }
}
