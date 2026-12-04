package me.happy.rustbeds.utils;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

/** A saved respawn destination that can be read even when its world is unloaded. */
public record PendingSpawn(String worldName, double x, double y, double z, float yaw, float pitch) {
    private static final String VERSION_PREFIX = ":1:";

    public PendingSpawn {
        if (!PointCoordinates.isWorldNameValid(worldName)) {
            throw new IllegalArgumentException("Invalid pending spawn");
        }
        new PointCoordinates(x, y, z, yaw, pitch);
    }

    public static PendingSpawn fromLocation(Location location) {
        World world = location.getWorld();
        if (world == null) {
            throw new IllegalArgumentException("Pending spawn needs a world");
        }
        return fromCoordinates(world.getName(), PointCoordinates.fromLocation(location));
    }

    public String encode() {
        // The leading colon distinguishes this format from legacy records. The world name is last.
        return VERSION_PREFIX + coordinates().encode() + ":" + worldName;
    }

    /** Returns null for malformed or absent data. World availability is checked separately. */
    public static PendingSpawn decode(String encoded) {
        if (encoded == null) {
            return null;
        }
        try {
            if (encoded.startsWith(VERSION_PREFIX)) {
                String[] fields = encoded.split(":", 8);
                return fields.length == 8 ? parse(fields[7], fields, 2, true) : null;
            }

            String[] fields = encoded.split(":", -1);
            return switch (fields.length) {
                case 4 -> parse(fields[0], fields, 1, false);
                case 6 -> parse(fields[0], fields, 1, true);
                default -> null;
            };
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static PendingSpawn parse(String worldName, String[] fields, int start, boolean hasRotation) {
        return fromCoordinates(worldName, PointCoordinates.parse(fields, start, hasRotation));
    }

    private static PendingSpawn fromCoordinates(String worldName, PointCoordinates coordinates) {
        return new PendingSpawn(worldName, coordinates.x(), coordinates.y(), coordinates.z(), coordinates.yaw(),
                coordinates.pitch());
    }

    private PointCoordinates coordinates() {
        return new PointCoordinates(x, y, z, yaw, pitch);
    }

    /** Resolves a currently loaded world without loading it. */
    public Location resolve() {
        World world = Bukkit.getWorld(worldName);
        return world == null ? null : coordinates().in(world);
    }
}
