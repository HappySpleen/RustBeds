package me.happy.rustbeds.utils;

import org.bukkit.Location;
import org.bukkit.World;

/** Shared numeric fields for saved points, pending spawns, and audit output. */
public record PointCoordinates(double x, double y, double z, float yaw, float pitch) {
    public PointCoordinates {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !Float.isFinite(pitch)) {
            throw new IllegalArgumentException("Non-finite coordinates or rotation");
        }
    }

    public static PointCoordinates fromLocation(Location location) {
        return new PointCoordinates(location.getX(), location.getY(), location.getZ(), location.getYaw(),
                location.getPitch());
    }

    public static PointCoordinates decode(String encoded) {
        if (encoded == null) {
            return null;
        }
        String[] fields = encoded.split(":", -1);
        if (fields.length != 3 && fields.length != 5) {
            return null;
        }
        try {
            return parse(fields, 0, fields.length == 5);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    static PointCoordinates parse(String[] fields, int first, boolean rotated) {
        return new PointCoordinates(Double.parseDouble(fields[first]), Double.parseDouble(fields[first + 1]),
                Double.parseDouble(fields[first + 2]), rotated ? Float.parseFloat(fields[first + 3]) : 0.0f,
                rotated ? Float.parseFloat(fields[first + 4]) : 0.0f);
    }

    public static boolean isWorldNameValid(String name) {
        return name != null && !name.isBlank() && name.indexOf('\0') < 0;
    }

    public String encodePosition() {
        return x + ":" + y + ":" + z;
    }

    public String encode() {
        return encodePosition() + ":" + yaw + ":" + pitch;
    }

    public boolean fitsBlockAddress() {
        return fitsBlockAxis(x) && fitsBlockAxis(y) && fitsBlockAxis(z);
    }

    private static boolean fitsBlockAxis(double value) {
        return value >= Integer.MIN_VALUE && value < Integer.MAX_VALUE + 1.0;
    }

    public Location in(World world) {
        return new Location(world, x, y, z, yaw, pitch);
    }
}
