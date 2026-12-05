package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.IntStream;

public final class LegacyImportChecks {
    private static final String OWNERSHIP_MARKER = "legacy-bed-ownership-yaml-migrated";
    private static final String ANCHOR_MARKER = "legacy-respawn-anchor-yaml-migrated";
    private static final String DISCOVERY_MARKER = "legacy-player-discovery-complete";

    private final RustBeds plugin;
    private final PlayerBedStore beds;
    private final RespawnAnchorStore anchors;
    private final Path directory;
    private final Connection observer;

    private LegacyImportChecks(RustBeds plugin, Connection observer) {
        this.plugin = plugin;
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
            checks.startupDiscovery(world);
            try (var reads = new LegacyReads(plugin, world, List.of())) {
                checks.ownershipYaml(reads);
            }
            checks.anchorYaml();
        }
    }

    public static void settingsReloadDiscovery(RustBeds plugin, World world) throws Exception {
        List<UUID> roster = IntStream.range(0, 128).mapToObj(ignored -> UUID.randomUUID()).toList();
        PlayerBedStore store = plugin.getPlayerBedStore();
        try (var reads = new LegacyReads(plugin, world, roster)) {
            var none = new ReadCounts(0, 0, 0, 0, 0);
            plugin.reloadPluginSettings();
            reads.expect("new settings reload", none);

            UUID migrated = roster.getFirst();
            reads.save(migrated).set(PluginKeys.beds(), PluginKeys.bedsDataType(),
                    points(UUID.randomUUID().toString(), "Previously migrated point"));
            require(store.importLegacyBeds(reads.player(migrated)) == LegacyImportResult.IMPORTED, "migrated fixture");
            reads.reset();
            plugin.reloadPluginSettings();
            reads.expect("migrated settings reload", none);

            UUID partial = roster.get(1);
            String imported = UUID.randomUUID().toString();
            var mixed = points(imported, "Partially imported point");
            mixed.getPlayerBedData().put("invalid-id", point("Unresolved legacy point"));
            reads.save(partial).set(PluginKeys.beds(), PluginKeys.bedsDataType(), mixed);
            require(store.importLegacyBeds(reads.player(partial)) == LegacyImportResult.MALFORMED_SOURCE
                    && store.readOwnedPoint(partial, imported) != null, "partial fixture");
            reads.reset();
            plugin.reloadPluginSettings();
            reads.expect("partial settings reload without pending removals", none);
        }
    }

    private void startupDiscovery(World world) throws Exception {
        require(meta(DISCOVERY_MARKER), "fresh Paper startup records discovery after an empty roster");
        execute("DELETE FROM meta WHERE key = '" + DISCOVERY_MARKER + "'");
        UUID migrated = UUID.randomUUID();
        UUID partial = UUID.randomUUID();
        UUID empty = UUID.randomUUID();
        var discover = PlayerBedStore.class.getDeclaredMethod("discoverLegacyPlayers");
        discover.setAccessible(true);
        try (var reads = new LegacyReads(plugin, world, List.of(migrated, partial, empty))) {
            var oldSave = LegacyBedSerializationChecks.historicalSaves().getFirst();
            reads.save(migrated).set(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY, oldSave.payload());
            String kept = UUID.randomUUID().toString();
            var mixed = points(kept, "Valid point from partial source");
            mixed.getPlayerBedData().put("invalid-id", point("Malformed offline point"));
            var partialSave = reads.save(partial);
            partialSave.set(PluginKeys.beds(), PluginKeys.bedsDataType(), mixed);
            byte[] original = partialSave.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY);

            discover.invoke(beds);
            reads.expect("startup with an incomplete upgrade", new ReadCounts(1, 0, 5, 2, 3));
            BedData historical = beds.readOwnedPoint(migrated, LegacyBedSerializationChecks.POINT_ID);
            require(historical != null && historical.getRespawnPointType() == BedData.RespawnPointType.BED
                            && historical.isPrimary() && playerMarker(migrated),
                    "bulk discovery imports offline PDC-only legacy beds");
            require(beds.readOwnedPoint(partial, kept) != null && !playerMarker(partial) && !meta(DISCOVERY_MARKER)
                            && Arrays.equals(original, partialSave.get(PluginKeys.beds(), PersistentDataType.BYTE_ARRAY)),
                    "partial startup preserves useful rows and leaves discovery eligible for retry");

            beds.reload();
            reads.expect("reload while startup discovery remains incomplete", new ReadCounts(0, 0, 0, 0, 0));
            mixed.getPlayerBedData().remove("invalid-id");
            partialSave.set(PluginKeys.beds(), PluginKeys.bedsDataType(), mixed);
            discover.invoke(beds);
            reads.expect("startup after repair", new ReadCounts(1, 0, 4, 1, 2));
            require(playerMarker(partial) && meta(DISCOVERY_MARKER), "repaired upgrade completes discovery");

            try (var reopened = new PlayerBedStore(plugin)) {
                require(reopened.readOwnedPoint(partial, kept) != null, "reopened store retains repaired ownership");
                reads.expect("startup after completed discovery", new ReadCounts(0, 0, 0, 0, 0));
            }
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
            require(point != null && point.isRespawnAnchor() == (save.material() == Material.RESPAWN_ANCHOR)
                            && save.name().equals(point.getBedName()) && point.getBedMaterial() == save.material()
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

    private void ownershipYaml(LegacyReads reads) throws Exception {
        Path file = directory.resolve("bed-ownership.yml");
        require(importOwnership() == LegacyImportResult.SOURCE_MISSING && !meta(OWNERSHIP_MARKER),
                "missing ownership file stays eligible for import");
        Files.createDirectory(file);
        try {
            require(importOwnership() == LegacyImportResult.SOURCE_READ_FAILED,
                    "unreadable ownership path is distinct from a missing file");
        } finally {
            Files.delete(file);
        }

        UUID player = UUID.randomUUID();
        UUID latePlayer = UUID.randomUUID();
        String removed = UUID.randomUUID().toString();
        String kept = UUID.randomUUID().toString();
        String lateRemoval = UUID.randomUUID().toString();
        var points = points(removed, "Destroyed legacy point");
        BedData keptPoint = point("Kept current point");
        keptPoint.setPrimary(false);
        points.getPlayerBedData().put(kept, keptPoint);
        require(beds.savePlayerBeds(player, points), "ownership fixture committed");
        require(beds.queuePendingMessage(player, "Already queued"), "existing message committed");
        byte[] invalidEncoding = {(byte) 0xC3, (byte) 0x28};
        Files.write(file, invalidEncoding);
        require(importOwnership() == LegacyImportResult.MALFORMED_SOURCE
                        && !meta(OWNERSHIP_MARKER) && Arrays.equals(invalidEncoding, Files.readAllBytes(file)),
                "malformed UTF-8 is a data error and the file is preserved");
        String removals = "pending-removals:\n  " + player + ":\n  - " + removed + "\n  - "
                + removed.toUpperCase(Locale.ROOT) + "\n  " + latePlayer + ":\n  - "
                + lateRemoval.toUpperCase(Locale.ROOT) + "\n";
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
        var playerSave = reads.save(player);
        playerSave.set(PluginKeys.beds(), PersistentDataType.STRING, "Needs repair");
        require(importOwnership() == LegacyImportResult.MALFORMED_SOURCE
                        && beds.readOwnedPoint(player, removed) != null && !meta(OWNERSHIP_MARKER),
                "pending removals wait for a failed player-data import to be resolved");
        reads.expect("pending removals with a failed source", new ReadCounts(0, 1, 1, 0, 1));
        String unscanned = UUID.randomUUID().toString();
        var oldSave = points(removed, "Outdated point name");
        oldSave.getPlayerBedData().put(unscanned, point("Unscanned point discovered through pending removals"));
        playerSave.set(PluginKeys.beds(), PluginKeys.bedsDataType(), oldSave);
        execute("""
                CREATE TRIGGER fail_legacy_message BEFORE INSERT ON pending_messages
                WHEN NEW.message = 'Second legacy message'
                BEGIN SELECT RAISE(ABORT, 'ownership migration interrupted'); END
                """);
        try {
            require(importOwnership() == LegacyImportResult.STORAGE_FAILED,
                    "ownership write failure is classified");
            require(beds.readOwnedPoint(player, removed).isPrimary() && !meta(OWNERSHIP_MARKER),
                    "ownership failure restored removed row, primary selection, and marker state");
            require(playerMarker(player) && beds.readOwnedPoint(player, unscanned) != null,
                    "a named player outside the offline roster was imported before applying removals");
            require(!pointMarker(latePlayer, lateRemoval), "ownership write failure rolled back the removal marker");
            require(pending(player).equals(List.of("Already queued")), "earlier queued messages rolled back");
            require(Files.readString(file).equals(valid), "ownership source survives failure");
        } finally {
            execute("DROP TRIGGER fail_legacy_message");
        }
        reads.expect("pending removals after source repair with a failed commit", new ReadCounts(0, 2, 3, 2, 2));
        plugin.reloadPluginSettings();
        reads.expect("settings reload with pending removals", new ReadCounts(0, 2, 2, 1, 1));
        require(meta(OWNERSHIP_MARKER), "ownership YAML commits on settings reload retry");
        require(beds.readOwnedPoint(player, removed) == null && beds.readOwnedPoint(player, kept).isPrimary(),
                "legacy removal applied once with a fallback primary");
        List<String> messages = pending(player);
        require(messages.size() == 4 && messages.get(0).equals("Already queued")
                        && messages.get(1).contains("Destroyed legacy point")
                        && messages.subList(2, 4).equals(List.of("First legacy message", "Second legacy message")),
                "duplicate removals and messages coalesced in source order");
        require(importOwnership() == LegacyImportResult.ALREADY_IMPORTED
                        && pending(player).equals(messages) && Files.readString(file).equals(valid),
                "ownership retry after success does not replay or rewrite the source");
        require(beds.importLegacyBeds(reads.player(player)) == LegacyImportResult.ALREADY_IMPORTED
                        && beds.readOwnedPoint(player, removed) == null,
                "a completed player import cannot resurrect an applied pending removal");
        require(!playerMarker(latePlayer) && pointMarker(latePlayer, lateRemoval),
                "a missing player save records only the removed ID");
        String lateKept = UUID.randomUUID().toString();
        var restored = points(lateRemoval.toUpperCase(Locale.ROOT), "Removed point from restored save");
        restored.getPlayerBedData().put(lateKept, point("Other point from restored save"));
        reads.save(latePlayer).set(PluginKeys.beds(), PluginKeys.bedsDataType(), restored);
        require(beds.importLegacyBeds(reads.player(latePlayer)) == LegacyImportResult.IMPORTED
                        && beds.readOwnedPoint(latePlayer, lateRemoval.toUpperCase(Locale.ROOT)) == null
                        && beds.readOwnedPoint(latePlayer, lateKept).isPrimary(),
                "a later player save cannot resurrect the removed ID and can still import its other points");
    }

    private void assertMalformedOwnership(Path file, String contents, UUID player, String uuid) throws Exception {
        Files.writeString(file, contents);
        require(importOwnership() == LegacyImportResult.MALFORMED_SOURCE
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

    private LegacyImportResult importOwnership() throws Exception {
        var migrate = PlayerBedStore.class.getDeclaredMethod("migrateLegacyOwnershipYaml");
        migrate.setAccessible(true);
        return (LegacyImportResult) migrate.invoke(beds);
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

    private boolean pointMarker(UUID player, String point) throws SQLException {
        try (var statement = observer.prepareStatement(
                "SELECT 1 FROM legacy_player_point_imports WHERE player_uuid = ? AND bed_uuid = ?")) {
            statement.setString(1, player.toString());
            statement.setString(2, point);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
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
        return offlinePlayer(id, () -> data);
    }

    private static OfflinePlayer offlinePlayer(UUID id, Supplier<PersistentDataContainer> readData) {
        return (OfflinePlayer) Proxy.newProxyInstance(LegacyImportChecks.class.getClassLoader(),
                new Class<?>[] {OfflinePlayer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getPersistentDataContainer" -> readData.get();
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    private record ReadCounts(int scans, int lookups, int playerMarkers, int pointMarkers, int pdcReads) {}

    private static final class LegacyReads implements AutoCloseable {
        private final RustBeds plugin;
        private final PlayerBedStore store;
        private final Field serverField = JavaPlugin.class.getDeclaredField("server");
        private final Field connectionField = PlayerBedStore.class.getDeclaredField("connection");
        private final Server server;
        private final Connection connection;
        private final OfflinePlayer[] roster;
        private final PersistentDataContainer empty;
        private final Map<UUID, PersistentDataContainer> saves = new HashMap<>();
        private int scans;
        private int lookups;
        private int playerMarkers;
        private int pointMarkers;
        private int pdcReads;

        LegacyReads(RustBeds plugin, World world, List<UUID> roster) throws ReflectiveOperationException {
            this.plugin = plugin;
            this.store = plugin.getPlayerBedStore();
            this.roster = roster.stream().map(this::player).toArray(OfflinePlayer[]::new);
            empty = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
            serverField.setAccessible(true);
            connectionField.setAccessible(true);
            server = plugin.getServer();
            connection = (Connection) connectionField.get(store);
            serverField.set(plugin, Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Server.class}, this::countServerRead));
            connectionField.set(store, Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] {Connection.class}, this::countMarkerRead));
        }

        PersistentDataContainer save(UUID id) {
            return saves.computeIfAbsent(id, ignored -> empty.getAdapterContext().newPersistentDataContainer());
        }

        OfflinePlayer player(UUID id) {
            return offlinePlayer(id, () -> {
                pdcReads++;
                return saves.getOrDefault(id, empty);
            });
        }

        private Object countServerRead(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getName().equals("getOfflinePlayers")) {
                scans++;
                return roster;
            }
            if (method.getName().equals("getOfflinePlayer") && args[0] instanceof UUID id) {
                lookups++;
                return player(id);
            }
            return invoke(server, method, args);
        }

        private Object countMarkerRead(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getName().equals("prepareStatement") && args[0] instanceof String sql) {
                if (sql.startsWith("SELECT 1 FROM legacy_player_imports")) {
                    playerMarkers++;
                }
                if (sql.startsWith("SELECT bed_uuid FROM legacy_player_point_imports")) {
                    pointMarkers++;
                }
            }
            return invoke(connection, method, args);
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException exception) {
                throw exception.getCause();
            }
        }

        void expect(String fixture, ReadCounts expected) {
            var actual = new ReadCounts(scans, lookups, playerMarkers, pointMarkers, pdcReads);
            plugin.getLogger().info("Legacy reads for " + fixture + " " + actual);
            require(actual.equals(expected), fixture + " expected " + expected + ", got " + actual);
            reset();
        }

        void reset() {
            scans = 0;
            lookups = 0;
            playerMarkers = 0;
            pointMarkers = 0;
            pdcReads = 0;
        }

        @Override
        public void close() throws IllegalAccessException {
            serverField.set(plugin, server);
            connectionField.set(store, connection);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
