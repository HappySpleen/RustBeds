package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class LegacyImportChecks {
    private static final String OWNERSHIP_MARKER = "legacy-bed-ownership-yaml-migrated";
    private static final String ANCHOR_MARKER = "legacy-respawn-anchor-yaml-migrated";

    private final PlayerBedStore beds;
    private final RespawnAnchorStore anchors;
    private final Path directory;
    private final Connection observer;

    private LegacyImportChecks(RustBeds plugin, Connection observer) {
        this.beds = plugin.getPlayerBedStore();
        this.anchors = plugin.getRespawnAnchorStore();
        this.directory = plugin.getDataFolder().toPath();
        this.observer = observer;
    }

    public static void run(RustBeds plugin, World world) throws Exception {
        try (Connection observer = DriverManager.getConnection("jdbc:sqlite:"
                + plugin.getDataFolder().toPath().resolve("respawn-points.db"))) {
            var checks = new LegacyImportChecks(plugin, observer);
            checks.playerData(world.getPersistentDataContainer());
            LegacyBedSerializationChecks.run();
            checks.historicalPlayerData(world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer());
            checks.ownershipYaml();
            checks.anchorYaml();
        }
    }

    private void historicalPlayerData(PersistentDataContainer data) throws Exception {
        UUID playerId = UUID.randomUUID();
        OfflinePlayer player = offlinePlayer(playerId, data);
        var key = PluginKeys.beds();
        data.set(key, PersistentDataType.STRING, "wrong PDC type");
        require(beds.importLegacyBeds(player) == LegacyImportResult.MALFORMED_SOURCE && !playerMarker(playerId),
                "present key with the wrong PDC type is malformed");

        byte[] rejected = PluginSerializationUtils.serialize(UUID.randomUUID());
        data.set(key, PersistentDataType.BYTE_ARRAY, rejected);
        require(beds.importLegacyBeds(player) == LegacyImportResult.MALFORMED_SOURCE && !playerMarker(playerId)
                        && Arrays.equals(rejected, data.get(key, PersistentDataType.BYTE_ARRAY)),
                "rejected legacy bytes remain available for repair and do not complete the import");

        for (var save : LegacyBedSerializationChecks.historicalSaves()) {
            byte[] payload = save.payload();
            data.set(key, PersistentDataType.BYTE_ARRAY, payload);
            require(beds.importLegacyBeds(player) == LegacyImportResult.IMPORTED && playerMarker(playerId),
                    "historical PDC payload imports into SQLite after correction");
            BedData point = beds.readOwnedPoint(playerId, LegacyBedSerializationChecks.POINT_ID);
            require(point != null && save.name().equals(point.getBedName()) && point.getBedMaterial() == save.material()
                            && point.isPrimary() && "legacy.world".equals(point.getBedWorld())
                            && Arrays.equals(payload, data.get(key, PersistentDataType.BYTE_ARRAY)),
                    "historical SQLite point and original PDC bytes are intact");
            playerId = UUID.randomUUID();
            player = offlinePlayer(playerId, data);
        }
    }

    private void playerData(PersistentDataContainer data) throws Exception {
        UUID playerId = UUID.randomUUID();
        OfflinePlayer player = offlinePlayer(playerId, data);
        String existing = UUID.randomUUID().toString();
        String added = UUID.randomUUID().toString();
        require(beds.importLegacyBeds(player) == LegacyImportResult.SOURCE_MISSING && !playerMarker(playerId),
                "missing player payload is retryable");
        require(beds.savePlayerBeds(playerId, points(existing, "Current SQLite point")), "SQLite fixture committed");
        try {
            var legacy = points(existing.toUpperCase(Locale.ROOT), "Older duplicate");
            legacy.getPlayerBedData().put(existing, point("Ambiguous duplicate"));
            data.set(PluginKeys.beds(), PluginKeys.bedsDataType(), legacy);
            require(beds.importLegacyBeds(player) == LegacyImportResult.MALFORMED_SOURCE && !playerMarker(playerId),
                    "case-equivalent duplicate source UUIDs are malformed");
            legacy.getPlayerBedData().remove(existing);
            legacy.getPlayerBedData().put(added, point("Imported point"));
            data.set(PluginKeys.beds(), PluginKeys.bedsDataType(), legacy);
            byte[] source = data.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY);
            execute("""
                    CREATE TRIGGER fail_player_marker BEFORE INSERT ON legacy_player_imports
                    BEGIN SELECT RAISE(ABORT, 'player completion marker failure'); END
                    """);
            try {
                require(beds.importLegacyBeds(player) == LegacyImportResult.STORAGE_FAILED,
                        "player marker failure is a storage error");
                require(beds.readOwnedPoint(playerId, added) == null && !playerMarker(playerId),
                        "marker failure rolled back imported ownership");
                require(Arrays.equals(source, data.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY)),
                        "player payload survives failed import");
            } finally {
                execute("DROP TRIGGER fail_player_marker");
            }
            require(beds.importLegacyBeds(player) == LegacyImportResult.IMPORTED && playerMarker(playerId),
                    "player import commits on retry");
            require("Current SQLite point".equals(beds.readOwnedPoint(playerId, existing).getBedName())
                            && beds.readOwnedPoint(playerId, existing).isPrimary()
                            && beds.readOwnedPoint(playerId, existing.toUpperCase(Locale.ROOT)) == null,
                    "current SQLite row and primary selection win over the legacy duplicate");
            require("Imported point".equals(beds.readOwnedPoint(playerId, added).getBedName())
                            && !beds.readOwnedPoint(playerId, added).isPrimary(),
                    "import adds the missing legacy row");
            require(beds.importLegacyBeds(player) == LegacyImportResult.ALREADY_IMPORTED,
                    "repeated import uses completion marker");
            require(Arrays.equals(source, data.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY)),
                    "successful player import preserves PDC bytes");
        } finally {
            data.remove(PluginKeys.beds());
        }
    }

    private void ownershipYaml() throws Exception {
        Path file = directory.resolve("bed-ownership.yml");
        require(importOwnership(Map.of()) == LegacyImportResult.SOURCE_MISSING && !meta(OWNERSHIP_MARKER),
                "missing ownership file stays eligible for import");
        Files.createDirectory(file);
        try {
            require(importOwnership(Map.of()) == LegacyImportResult.SOURCE_READ_FAILED,
                    "unreadable ownership path is distinct from a missing file");
        } finally {
            Files.delete(file);
        }

        UUID player = UUID.randomUUID();
        String removed = UUID.randomUUID().toString();
        String kept = UUID.randomUUID().toString();
        var points = points(removed, "Destroyed legacy point");
        BedData keptPoint = point("Kept current point");
        keptPoint.setPrimary(false);
        points.getPlayerBedData().put(kept, keptPoint);
        require(beds.savePlayerBeds(player, points), "ownership fixture committed");
        require(beds.queuePendingMessage(player, "Already queued"), "existing message committed");
        byte[] invalidEncoding = {(byte) 0xC3, (byte) 0x28};
        Files.write(file, invalidEncoding);
        require(importOwnership(Map.of()) == LegacyImportResult.MALFORMED_SOURCE
                        && !meta(OWNERSHIP_MARKER) && Arrays.equals(invalidEncoding, Files.readAllBytes(file)),
                "malformed UTF-8 is a data error and the file is preserved");
        String removals = "pending-removals:\n  " + player + ":\n  - " + removed + "\n  - "
                + removed.toUpperCase(Locale.ROOT) + "\n";
        assertMalformedOwnership(file, removals + "pending-messages:\n  " + player + ": [42]\n", player, removed);
        assertMalformedOwnership(file, "pending-removals: [\n", player, removed);
        assertMalformedOwnership(file, "pending-messages: {}\npending-messages: {}\n", player, removed);

        String valid = """
                owners: {}
                %spending-messages:
                  %s:
                  - Already queued
                  - First legacy message
                  - First legacy message
                  - Second legacy message
                """.formatted(removals, player);
        Files.writeString(file, valid);
        require(importOwnership(Map.of(player, LegacyImportResult.MALFORMED_SOURCE))
                        == LegacyImportResult.MALFORMED_SOURCE
                        && beds.readOwnedPoint(player, removed) != null && !meta(OWNERSHIP_MARKER),
                "pending removals wait for a failed player-data import to be resolved");
        execute("""
                CREATE TRIGGER fail_legacy_message BEFORE INSERT ON pending_messages
                WHEN NEW.message = 'Second legacy message'
                BEGIN SELECT RAISE(ABORT, 'ownership migration interrupted'); END
                """);
        try {
            require(importOwnership(Map.of()) == LegacyImportResult.STORAGE_FAILED,
                    "ownership write failure is classified");
            require(beds.readOwnedPoint(player, removed).isPrimary() && !meta(OWNERSHIP_MARKER),
                    "ownership failure restored removed row, primary selection, and marker state");
            require(pending(player).equals(List.of("Already queued")), "earlier queued messages rolled back");
            require(Files.readString(file).equals(valid), "ownership source survives failure");
        } finally {
            execute("DROP TRIGGER fail_legacy_message");
        }
        require(importOwnership(Map.of()) == LegacyImportResult.IMPORTED && meta(OWNERSHIP_MARKER),
                "ownership YAML commits on retry");
        require(beds.readOwnedPoint(player, removed) == null && beds.readOwnedPoint(player, kept).isPrimary(),
                "legacy removal applied once with a fallback primary");
        List<String> messages = pending(player);
        require(messages.size() == 4 && messages.get(0).equals("Already queued")
                        && messages.get(1).contains("Destroyed legacy point")
                        && messages.subList(2, 4).equals(List.of("First legacy message", "Second legacy message")),
                "duplicate removals and messages coalesced in source order");
        require(importOwnership(Map.of()) == LegacyImportResult.ALREADY_IMPORTED
                        && pending(player).equals(messages) && Files.readString(file).equals(valid),
                "ownership retry after success does not replay or rewrite the source");
    }

    private void assertMalformedOwnership(Path file, String contents, UUID player, String uuid) throws Exception {
        Files.writeString(file, contents);
        require(importOwnership(Map.of()) == LegacyImportResult.MALFORMED_SOURCE
                        && beds.readOwnedPoint(player, uuid) != null && !meta(OWNERSHIP_MARKER)
                        && Files.readString(file).equals(contents),
                "malformed ownership YAML cannot apply any removals or completion marker");
    }

    private void anchorYaml() throws Exception {
        Path file = directory.resolve("respawn-anchor-registry.yml");
        require(importAnchors() == LegacyImportResult.SOURCE_MISSING && !meta(ANCHOR_MARKER),
                "missing anchor source is retryable");
        String existing = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String existingLocation = "legacy.world;10;64;-1";
        String firstLocation = "legacy.world;20;64;-2";
        String secondLocation = "legacy.world;30;64;-3";
        try (var statement = observer.prepareStatement("INSERT INTO respawn_anchors VALUES (?, ?)")) {
            statement.setString(1, existing);
            statement.setString(2, existingLocation);
            require(statement.executeUpdate() == 1, "prior anchor fixture committed");
        }
        assertMalformedAnchors(file, "uuids:\n  " + first + ": [42]\n", first);
        assertMalformedAnchors(file, anchorYaml(first, firstLocation, second, "invalid location"), first);
        assertMalformedAnchors(file, anchorYaml(first, firstLocation, second, firstLocation), first);
        assertMalformedAnchors(file, anchorYaml(first, firstLocation, second, existingLocation), first);
        require(existingLocation.equals(anchorLocation(existing)), "ambiguous source did not replace live registry");

        String valid = anchorYaml(existing, existingLocation, first, firstLocation,
                first.toUpperCase(Locale.ROOT), "legacy.world;020;64;-2", second, secondLocation);
        Files.writeString(file, valid);
        execute("""
                CREATE TRIGGER fail_legacy_anchor BEFORE INSERT ON respawn_anchors
                WHEN NEW.location_key = 'legacy.world;30;64;-3'
                BEGIN SELECT RAISE(ABORT, 'anchor migration interrupted'); END
                """);
        try {
            require(importAnchors() == LegacyImportResult.STORAGE_FAILED,
                    "anchor write failure is classified");
            require(existingLocation.equals(anchorLocation(existing)) && anchorLocation(first) == null
                            && anchorLocation(second) == null && !meta(ANCHOR_MARKER)
                            && Files.readString(file).equals(valid),
                    "anchor write failure rolled back earlier inserts and preserved the source");
        } finally {
            execute("DROP TRIGGER fail_legacy_anchor");
        }
        require(importAnchors() == LegacyImportResult.IMPORTED && meta(ANCHOR_MARKER),
                "anchor migration commits on retry");
        require(firstLocation.equals(anchorLocation(first)) && anchorLocation(first.toUpperCase(Locale.ROOT)) == null
                        && secondLocation.equals(anchorLocation(second)) && existingLocation.equals(anchorLocation(existing)),
                "canonical duplicate anchors collapsed without replacing an existing UUID");
        require(importAnchors() == LegacyImportResult.ALREADY_IMPORTED && Files.readString(file).equals(valid),
                "anchor retry after success preserves the source");
    }

    private void assertMalformedAnchors(Path file, String yaml, String first) throws Exception {
        Files.writeString(file, yaml);
        require(importAnchors() == LegacyImportResult.MALFORMED_SOURCE && !meta(ANCHOR_MARKER)
                        && anchorLocation(first) == null && Files.readString(file).equals(yaml),
                "malformed anchor YAML did not import any earlier valid record");
    }

    private LegacyImportResult importOwnership(Map<UUID, LegacyImportResult> failedPlayerImports) throws Exception {
        var migrate = PlayerBedStore.class.getDeclaredMethod("migrateLegacyOwnershipYaml", Map.class);
        migrate.setAccessible(true);
        return (LegacyImportResult) migrate.invoke(beds, failedPlayerImports);
    }

    private LegacyImportResult importAnchors() throws Exception {
        var migrate = RespawnAnchorStore.class.getDeclaredMethod("migrateLegacyYaml");
        migrate.setAccessible(true);
        return (LegacyImportResult) migrate.invoke(anchors);
    }

    private static String anchorYaml(String... pairs) {
        StringBuilder yaml = new StringBuilder("locations: {}\nuuids:\n");
        for (int index = 0; index < pairs.length; index += 2) {
            yaml.append("  ").append(pairs[index]).append(": ").append(pairs[index + 1]).append("\n");
        }
        return yaml.toString();
    }

    private String anchorLocation(String uuid) throws SQLException {
        try (var statement = observer.prepareStatement("SELECT location_key FROM respawn_anchors WHERE anchor_uuid = ?")) {
            statement.setString(1, uuid);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private List<String> pending(UUID player) throws SQLException {
        List<String> messages = new ArrayList<>();
        try (var statement = observer.prepareStatement(
                "SELECT message FROM pending_messages WHERE player_uuid = ? ORDER BY id")) {
            statement.setString(1, player.toString());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    messages.add(rows.getString(1));
                }
            }
        }
        return messages;
    }

    private boolean playerMarker(UUID player) throws SQLException {
        return markerExists("SELECT 1 FROM legacy_player_imports WHERE player_uuid = ?", player.toString());
    }

    private boolean meta(String key) throws SQLException {
        return markerExists("SELECT 1 FROM meta WHERE key = ?", key);
    }

    private boolean markerExists(String sql, String value) throws SQLException {
        try (var statement = observer.prepareStatement(sql)) {
            statement.setString(1, value);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void execute(String sql) throws SQLException {
        try (var statement = observer.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static PlayerBedsData points(String uuid, String name) {
        var data = new PlayerBedsData();
        data.getPlayerBedData().put(uuid, point(name));
        return data;
    }

    private static BedData point(String name) {
        return new BedData(BedData.RespawnPointType.BED, name, Material.RED_BED, "1:64:3", "1:64:3",
                "world", 0L, true);
    }

    private static OfflinePlayer offlinePlayer(UUID id, PersistentDataContainer data) {
        return (OfflinePlayer) Proxy.newProxyInstance(LegacyImportChecks.class.getClassLoader(),
                new Class<?>[] {OfflinePlayer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getPersistentDataContainer" -> data;
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
