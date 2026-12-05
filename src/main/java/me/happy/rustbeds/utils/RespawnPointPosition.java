package me.happy.rustbeds.utils;

import org.bukkit.block.Block;

record RespawnPointPosition(String world, String worldName, int x, int y, int z, boolean anchor) {
    static RespawnPointPosition of(Block block, boolean anchor) {
        String worldName = block.getWorld().getName();
        String world = anchor ? worldName : block.getWorld().key().asString();
        return new RespawnPointPosition(world, worldName, block.getX(), block.getY(), block.getZ(), anchor);
    }

    String anchorLocationKey() {
        return world + ";" + x + ";" + y + ";" + z;
    }

    boolean sameRegistryPosition(RespawnPointPosition other) {
        return anchor == other.anchor && x == other.x && y == other.y && z == other.z && world.equals(other.world);
    }

    String formatCoords() {
        return "X: " + x + " Y: " + y + " Z: " + z;
    }
}
