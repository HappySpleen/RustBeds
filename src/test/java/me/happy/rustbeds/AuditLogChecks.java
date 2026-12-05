package me.happy.rustbeds;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.AuditLog;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class AuditLogChecks {
    private static final String PREFIX = "audit-log.";
    private static final String DIVIDER = "-".repeat(80);

    static void run(RustBeds plugin, World world) throws Exception {
        var config = plugin.getConfig();
        Map<String, Object> previous = new LinkedHashMap<>();
        for (String setting : new String[] {"enabled", "format", "include-uuids", "include-spawn-coordinates",
                "coordinate-decimals", "divider"}) {
            previous.put(PREFIX + setting, config.get(PREFIX + setting));
        }
        var adminId = UUID.randomUUID();
        var ownerId = UUID.randomUUID();
        var targetId = UUID.randomUUID();
        var pointId = UUID.randomUUID().toString();
        var admin = player("AuditAdmin", adminId);
        var owner = player("AuditOwner", ownerId);
        var target = player("AuditTarget", targetId);
        var point = new BedData(BedData.RespawnPointType.ANCHOR, "Audit original", Material.RESPAWN_ANCHOR,
                "12:70:-24", "12.125:70:-23.5", world.getName(), 0, false);
        try {
            config.set(PREFIX + "enabled", true);
            config.set(PREFIX + "format", "readable");
            config.set(PREFIX + "include-uuids", true);
            config.set(PREFIX + "include-spawn-coordinates", true);
            config.set(PREFIX + "coordinate-decimals", 3);
            config.set(PREFIX + "divider", true);
            AuditLog.initialize(plugin);
            AuditLog.logAdminRename(admin, owner, pointId, point, "Audit old", "Audit original");

            config.set(PREFIX + "include-uuids", false);
            config.set(PREFIX + "include-spawn-coordinates", false);
            config.set(PREFIX + "divider", false);
            AuditLog.logAdminRename(admin, owner, pointId, point, "Audit original", "Audit readable private");

            config.set(PREFIX + "format", "json");
            AuditLog.initialize(plugin);
            point.setBedName("Audit \"quoted\" \\ point");
            AuditLog.logAdminTeleport(admin, owner, target, pointId, point, true);

            config.set(PREFIX + "format", "logfmt");
            AuditLog.initialize(plugin);
            AuditLog.logAdminGrant(admin, owner, target, pointId, point, true);
            AuditLog.logPlayerDeath(target, new Location(world, -1.5, 71, 8.5));
            point.setBedName("Changed after logging");

            config.set(PREFIX + "enabled", false);
            AuditLog.initialize(plugin);
            AuditLog.logAdminRename(admin, owner, pointId, point, "Audit original", "Audit disabled");
            awaitWrites();
        } finally {
            previous.forEach(config::set);
            AuditLog.initialize(plugin);
        }

        String adminLog = readStream(plugin, "admin");
        int first = adminLog.indexOf("from \"Audit old\" to \"Audit original\"");
        int readablePrivate = adminLog.indexOf("from \"Audit original\" to \"Audit readable private\"");
        int jsonStart = adminLog.indexOf("{\"timestamp\":", readablePrivate);
        int logfmtStart = adminLog.indexOf("timestamp=\"", jsonStart + 1);
        require(first >= 0 && first < readablePrivate && readablePrivate < jsonStart && jsonStart < logfmtStart,
                "audit entries kept their order and configured format across refreshes");
        String readable = adminLog.substring(first, readablePrivate);
        require(readable.contains(pointId) && readable.contains(adminId.toString())
                        && readable.contains(ownerId.toString()) && readable.contains("12.125 70.000 -23.500")
                        && readable.contains(DIVIDER),
                "readable audit records include configured UUIDs, spawn location, precision, and divider");
        String hidden = adminLog.substring(readablePrivate, jsonStart);
        require(hidden.contains("Block Location:") && !hidden.contains("Spawn Location:")
                        && !hidden.contains("UUID:") && !hidden.contains(DIVIDER),
                "readable audit records honor disabled privacy fields and divider");

        var json = new Gson().fromJson(adminLog.substring(jsonStart, logfmtStart), JsonObject.class);
        require(json.get("action").getAsString().equals("teleport_point_world_policy_bypass")
                        && json.get("actor").getAsString().equals("AuditAdmin")
                        && json.get("owner").getAsString().equals("AuditOwner")
                        && json.get("target").getAsString().equals("AuditTarget")
                        && json.get("point").getAsString().equals("Audit \"quoted\" \\ point")
                        && json.get("block_location").getAsString().equals("12 70 -24")
                        && json.entrySet().stream().map(Map.Entry::getKey)
                                .noneMatch(key -> key.endsWith("_uuid") || key.equals("spawn_location")),
                "JSON preserves escaped names, bypass attribution, and privacy");

        String logfmt = adminLog.substring(logfmtStart).lines().findFirst().orElseThrow();
        require(logfmt.contains("action=\"give_point\"") && logfmt.contains("mode=\"Transfer\"")
                        && logfmt.contains("exclusive_bed=\"true\"") && logfmt.contains("target=\"AuditTarget\"")
                        && logfmt.contains("point=\"Audit \\\"quoted\\\" \\\\ point\"")
                        && !logfmt.contains("_uuid=") && !logfmt.contains("spawn_location=")
                        && !adminLog.contains("Audit disabled") && !adminLog.contains("Changed after logging"),
                "logfmt preserves escaping, transfer attribution, and privacy, and queued records are immutable");

        String playerLog = readStream(plugin, "player");
        require(playerLog.contains("action=\"player_death\"") && playerLog.contains("actor=\"AuditTarget\"")
                        && playerLog.contains("world=\"" + world.getName() + "\"")
                        && playerLog.contains("block_location=\"-2 71 8\"") && !adminLog.contains("player_death"),
                "death audit keeps block coordinates in the player stream");
    }

    static void awaitWrites() throws Exception {
        var writerField = AuditLog.class.getDeclaredField("writer");
        writerField.setAccessible(true);
        Object writer = writerField.get(null);
        var executorField = writer.getClass().getDeclaredField("executor");
        executorField.setAccessible(true);
        var executor = (ScheduledThreadPoolExecutor) executorField.get(writer);
        executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    private static String readStream(RustBeds plugin, String name) throws Exception {
        var contents = new StringBuilder();
        try (var files = Files.newDirectoryStream(plugin.getDataFolder().toPath().resolve("Logs"),
                name + "-audit-*.log")) {
            for (Path path : files) {
                contents.append(Files.readString(path));
            }
        }
        return contents.toString();
    }

    private static Player player(String name, UUID id) {
        return (Player) Proxy.newProxyInstance(AuditLogChecks.class.getClassLoader(),
                new Class<?>[] {Player.class}, (proxy, method, args) -> {
                    require(Bukkit.isPrimaryThread(), "audit snapshots read Bukkit players on the server thread");
                    return switch (method.getName()) {
                        case "getName" -> name;
                        case "getUniqueId" -> id;
                        case "getPlayer" -> proxy;
                        default -> throw new UnsupportedOperationException(method.getName());
                    };
                });
    }
}
