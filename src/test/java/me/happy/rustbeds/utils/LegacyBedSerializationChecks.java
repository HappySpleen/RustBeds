package me.happy.rustbeds.utils;

import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import org.bukkit.Material;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class LegacyBedSerializationChecks {
    static final String POINT_ID = "0868162c-a674-42a8-a7c3-1aa8838943be";

    public static void main(String[] args) throws IOException {
        run();
        System.out.println("LEGACY_BED_SERIALIZATION_CHECKS_PASSED");
    }

    static void run() throws IOException {
        for (HistoricalSave save : historicalSaves()) {
            PlayerBedsData decoded = PluginSerializationUtils.deserializeLegacyBeds(save.payload());
            require(decoded.getPlayerBedData().size() == 1, "historical save contains one point");
            BedData point = decoded.getPlayerBedData().get(POINT_ID);
            require(point != null && save.name().equals(point.getBedName()) && point.getBedMaterial() == save.material()
                            && point.isRespawnAnchor() == (save.material() == Material.RESPAWN_ANCHOR)
                            && point.isPrimary() == save.primary()
                            && java.util.Objects.equals(save.sharedBy(), point.getSharedByName())
                            && "legacy.world".equals(point.getBedWorld()) && point.getBedCooldown() == 123456L
                            && "10.0:64.0:-2.0".equals(point.getBedCoords())
                            && "10.5:65.0:-1.5".equals(point.getBedSpawnCoords()),
                    "decoded original point fields from " + save.name());
        }

        // 3e20962 predates world-aware beds and had a different BedData serialVersionUID.
        requireRejected(readFixture("InitialBed"), "serialVersionUID");
        requireRejected(PluginSerializationUtils.serialize(new HashMap<>()), "Expected serialized PlayerBedsData");
        requireRejected(PluginSerializationUtils.serialize("x".repeat(1024 * 1024)), "exceeds 1048576 bytes");

        var unexpected = new PlayerBedsData();
        rawPoints(unexpected).put(POINT_ID, UUID.randomUUID());
        requireRejected(PluginSerializationUtils.serialize(unexpected), "Unexpected legacy bed class java.util.UUID");

        var nested = new PlayerBedsData();
        Map<Object, Object> level = rawPoints(nested);
        for (int depth = 0; depth < 20; depth++) {
            var child = new HashMap<Object, Object>();
            level.put(POINT_ID, child);
            level = child;
        }
        requireRejected(PluginSerializationUtils.serialize(nested), "Unexpected nested map");

        var largeMap = new PlayerBedsData();
        BedData repeated = bed("Repeated point");
        for (int index = 0; index < 7_000; index++) {
            largeMap.getPlayerBedData().put(Integer.toString(index), repeated);
        }
        requireRejected(PluginSerializationUtils.serialize(largeMap), "exceeds capacity 8192");

        var manyReferences = new PlayerBedsData();
        for (int index = 0; index < 5_000; index++) {
            String name = Integer.toString(index);
            manyReferences.getPlayerBedData().put(name, bed(name));
        }
        requireRejected(PluginSerializationUtils.serialize(manyReferences), "exceeds 32768 references");
    }

    static List<HistoricalSave> historicalSaves() {
        // ObjectOutputStream fixtures generated from the historical model sources at these commits.
        return List.of(
                new HistoricalSave("WorldAwareBed", Material.BLUE_BED, false, null), // 985fe7a
                new HistoricalSave("RenamedAnchor", Material.RESPAWN_ANCHOR, true, null), // f64d1a4
                new HistoricalSave("RustBedsSharedBed", Material.BLUE_BED, true, "HistoricalOwner") // 41965dd
        );
    }

    record HistoricalSave(String name, Material material, boolean primary, String sharedBy) {
        byte[] payload() throws IOException {
            return readFixture(name);
        }
    }

    private static byte[] readFixture(String name) throws IOException {
        try (var input = LegacyBedSerializationChecks.class.getResourceAsStream(name + ".ser")) {
            require(input != null, "missing historical fixture " + name);
            return input.readAllBytes();
        }
    }

    private static BedData bed(String name) {
        return new BedData(BedData.RespawnPointType.BED, name, Material.BLUE_BED, "10:64:-2",
                "10.5:65:-1.5", "legacy.world", 0, false, "HistoricalOwner");
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> rawPoints(PlayerBedsData data) {
        return (Map<Object, Object>) (Map<?, ?>) data.getPlayerBedData();
    }

    private static void requireRejected(byte[] payload, String reason) {
        try {
            PluginSerializationUtils.deserializeLegacyBeds(payload);
        } catch (IllegalArgumentException exception) {
            require(exception.getMessage().contains(reason), "expected " + reason + ", got " + exception.getMessage());
            return;
        }
        throw new AssertionError("accepted legacy payload expected to fail with " + reason);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
