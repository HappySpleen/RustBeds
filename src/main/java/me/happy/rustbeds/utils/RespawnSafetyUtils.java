package me.happy.rustbeds.utils;

import me.happy.rustbeds.RustBeds;
import org.bukkit.Fluid;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Campfire;
import org.bukkit.util.BoundingBox;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public final class RespawnSafetyUtils {
    private static final int DEFAULT_HORIZONTAL_RADIUS = 2;
    private static final double DEFAULT_VERTICAL_RADIUS = 0.5;
    private static final int MAX_HORIZONTAL_RADIUS = 4;
    private static final double MAX_VERTICAL_RADIUS = 2.0;
    private static final double MAX_CLEARANCE = 4.0;
    private static final double PLAYER_HALF_WIDTH = 0.3;
    private static final double STANDING_HEIGHT = 1.8;
    // Fences and walls can extend above the block that owns the collision shape.
    private static final int SUPPORT_LOOKBEHIND = 2;
    private static final double EPSILON = 1e-7;

    private RespawnSafetyUtils() {
    }

    public static int boundedHorizontalRadius(int radius) {
        return Math.clamp(radius, 0, MAX_HORIZONTAL_RADIUS);
    }

    public static double boundedVerticalRadius(double radius) {
        return Double.isFinite(radius) ? Math.clamp(radius, 0.0, MAX_VERTICAL_RADIUS) : DEFAULT_VERTICAL_RADIUS;
    }

    public static double boundedClearance(double height) {
        return Double.isFinite(height) ? Math.clamp(height, STANDING_HEIGHT, MAX_CLEARANCE) : STANDING_HEIGHT;
    }

    public record SearchResult(Location location, boolean unavailable) {
    }

    public static Location findSafeRespawnLocation(Location pointLocation, Location preferredLocation) {
        return searchLoadedTerrain(pointLocation, preferredLocation).location();
    }

    public static SearchResult searchLoadedTerrain(Location pointLocation, Location preferredLocation) {
        if (!isUsableLocation(pointLocation)) {
            return new SearchResult(null, true);
        }

        World world = pointLocation.getWorld();
        Location preferred = isUsableLocation(preferredLocation) && world.equals(preferredLocation.getWorld())
                ? preferredLocation : pointLocation;
        RustBeds plugin = RustBeds.getInstance();
        int horizontalRadius = plugin == null ? DEFAULT_HORIZONTAL_RADIUS : plugin.getSafeLocationHorizontalRadiusBlocks();
        double verticalRadius = plugin == null ? DEFAULT_VERTICAL_RADIUS : plugin.getSafeLocationVerticalRadiusBlocks();
        double requiredHeight = plugin == null ? STANDING_HEIGHT : plugin.getSafeLocationRequiredSpaceHeightBlocks();
        double height = boundedClearance(requiredHeight);

        SearchArea area = SearchArea.around(pointLocation, preferred.getY(), boundedHorizontalRadius(horizontalRadius),
                boundedVerticalRadius(verticalRadius), height);
        if (area.minX() > area.maxX() || area.minZ() > area.maxZ() || area.minY() > area.maxY()) {
            return new SearchResult(null, false);
        }

        var search = new Search(world, preferred, area, height);
        search.checkColumn(preferred.getX(), preferred.getZ());
        if (search.bestDistanceSquared == 0.0) {
            return new SearchResult(search.best, false);
        }
        for (int x = Location.locToBlock(area.minX()); x <= Location.locToBlock(area.maxX()); x++) {
            for (int z = Location.locToBlock(area.minZ()); z <= Location.locToBlock(area.maxZ()); z++) {
                if (x + 0.5 != preferred.getX() || z + 0.5 != preferred.getZ()) {
                    search.checkColumn(x + 0.5, z + 0.5);
                }
            }
        }
        return new SearchResult(search.best, search.best == null && search.unavailable);
    }

    /** Keep a verified selection available until the teleport provider runs its final checks. */
    public static void holdSelectedTerrain(Location point) {
        requestArea(point, false);
    }

    /** Requests only existing terrain for one point. Null means there are no chunks to request. */
    public static CompletableFuture<Void> requestNearbyChunks(Location point) {
        return requestArea(point, true);
    }

    private static CompletableFuture<Void> requestArea(Location point, boolean loadMissing) {
        if (!isUsableLocation(point)) {
            return null;
        }
        RustBeds plugin = RustBeds.getInstance();
        int margin = boundedHorizontalRadius(plugin == null ? DEFAULT_HORIZONTAL_RADIUS
                : plugin.getSafeLocationHorizontalRadiusBlocks()) + 2;
        return requestExistingChunks(point, margin, loadMissing);
    }

    static CompletableFuture<Void> requestExistingChunks(Location point, int margin) {
        return requestExistingChunks(point, margin, true);
    }

    private static CompletableFuture<Void> requestExistingChunks(Location point, int margin, boolean loadMissing) {
        if (!isUsableLocation(point)) {
            return null;
        }
        World world = point.getWorld();
        int limit = (int) world.getWorldBorder().getMaxCenterCoordinate();
        int blockX = point.getBlockX();
        int blockZ = point.getBlockZ();
        if (blockX < -limit || blockX > limit || blockZ < -limit || blockZ > limit) {
            return null;
        }
        List<CompletableFuture<?>> requests = new ArrayList<>();
        var hold = margin > 0 ? new BedsUtils.TerrainHold() : null;
        try {
            for (int x = (blockX - margin) >> 4; x <= (blockX + margin) >> 4; x++) {
                for (int z = (blockZ - margin) >> 4; z <= (blockZ + margin) >> 4; z++) {
                    if (world.isChunkLoaded(x, z)) {
                        if (hold != null) {
                            hold.retain(world, x, z);
                        }
                    } else if (loadMissing) {
                        var load = world.getChunkAtAsync(x, z, false);
                        requests.add(hold == null ? load : load.thenAccept(chunk -> {
                            // Paper completes chunk requests on the server thread.
                            if (chunk != null) {
                                hold.retain(world, chunk.getX(), chunk.getZ());
                            }
                        }));
                    }
                }
            }
        } catch (RuntimeException failure) {
            if (hold != null) {
                hold.finish();
            }
            throw failure;
        }
        if (requests.isEmpty()) {
            if (hold != null) {
                hold.finish();
            }
            return null;
        }
        var all = CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new));
        if (hold != null) {
            all.whenComplete((ignored, failure) -> {
                if (Bukkit.isPrimaryThread()) {
                    hold.finish();
                } else if (RustBeds.getInstance().isEnabled()) {
                    Bukkit.getScheduler().runTask(RustBeds.getInstance(), hold::finish);
                }
            });
        }
        return all;
    }

    public static boolean hasSafeRespawnLocation(Location pointLocation, Location preferredLocation) {
        return findSafeRespawnLocation(pointLocation, preferredLocation) != null;
    }

    private static boolean isUsableLocation(Location location) {
        return location != null && location.isWorldLoaded()
                && Double.isFinite(location.getX()) && Double.isFinite(location.getY()) && Double.isFinite(location.getZ())
                && Float.isFinite(location.getYaw()) && Float.isFinite(location.getPitch());
    }

    private static boolean isSafeRespawnSpace(World world, BoundingBox footprint) {
        int minX = Location.locToBlock(footprint.getMinX());
        int maxX = Location.locToBlock(Math.nextDown(footprint.getMaxX()));
        int minZ = Location.locToBlock(footprint.getMinZ());
        int maxZ = Location.locToBlock(Math.nextDown(footprint.getMaxZ()));
        // Include contact with the supporting layer, such as standing on magma.
        int minY = Math.max(world.getMinHeight(), Location.locToBlock(footprint.getMinY() - EPSILON));
        int maxY = Location.locToBlock(Math.nextDown(footprint.getMaxY()));

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                for (int y = minY; y <= maxY; y++) {
                    Block block = world.getBlockAt(x, y, z);
                    if (!block.getType().isAir()
                            && (isContactHazard(block) || intersectsFluid(block, footprint.getMinY()))) {
                        return false;
                    }
                }
            }
        }
        return !world.hasCollisionsIn(footprint);
    }

    private static boolean intersectsFluid(Block block, double feetY) {
        if (block.getY() + 1 <= feetY) {
            return false;
        }
        var fluid = block.getWorld().getFluidData(block.getX(), block.getY(), block.getZ());
        return fluid.getFluidType() != Fluid.EMPTY
                && block.getY() + fluid.computeHeight(block.getLocation()) > feetY;
    }

    private static boolean isContactHazard(Block block) {
        return switch (block.getType()) {
            case FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, SWEET_BERRY_BUSH, WITHER_ROSE, POWDER_SNOW,
                    POINTED_DRIPSTONE, COBWEB, NETHER_PORTAL, END_PORTAL, END_GATEWAY, MOVING_PISTON -> true;
            case CAMPFIRE, SOUL_CAMPFIRE -> ((Campfire) block.getBlockData()).isLit();
            default -> false;
        };
    }

    private record SearchArea(double minX, double maxX, double minY, double maxY, double minZ, double maxZ) {
        private static SearchArea around(Location point, double preferredY, int radius, double verticalRadius,
                double height) {
            World world = point.getWorld();
            WorldBorder border = world.getWorldBorder();
            Location center = border.getCenter();
            double halfSize = border.getSize() / 2;
            double limit = border.getMaxCenterCoordinate();
            // A whole-block radius includes every position in the outer columns. The border must
            // contain the entire standing footprint, including when the candidate center is inside it.
            double minX = Math.max((double) point.getBlockX() - radius,
                    Math.max(-limit, center.getX() - halfSize) + PLAYER_HALF_WIDTH);
            double maxX = Math.min(Math.nextDown((double) point.getBlockX() + radius + 1),
                    Math.min(limit, center.getX() + halfSize) - PLAYER_HALF_WIDTH);
            double minZ = Math.max((double) point.getBlockZ() - radius,
                    Math.max(-limit, center.getZ() - halfSize) + PLAYER_HALF_WIDTH);
            double maxZ = Math.min(Math.nextDown((double) point.getBlockZ() + radius + 1),
                    Math.min(limit, center.getZ() + halfSize) - PLAYER_HALF_WIDTH);
            return new SearchArea(minX, maxX, Math.max(world.getMinHeight(), preferredY - verticalRadius),
                    Math.min(world.getMaxHeight() - height, preferredY + verticalRadius), minZ, maxZ);
        }

        private boolean includesColumn(double x, double z) {
            return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }
    }

    private static final class Search {
        private final World world;
        private final Location preferred;
        private final SearchArea area;
        private final double height;
        private Location best;
        private double bestDistanceSquared = Double.POSITIVE_INFINITY;
        private boolean unavailable;

        private Search(World world, Location preferred, SearchArea area, double height) {
            this.world = world;
            this.preferred = preferred;
            this.area = area;
            this.height = height;
        }

        private void checkColumn(double x, double z) {
            if (!area.includesColumn(x, z)) {
                return;
            }
            double dx = x - preferred.getX();
            double dz = z - preferred.getZ();
            double horizontalDistanceSquared = dx * dx + dz * dz;
            if (horizontalDistanceSquared >= bestDistanceSquared) {
                return;
            }

            int blockX = Location.locToBlock(x);
            int blockZ = Location.locToBlock(z);
            if (!world.isChunkLoaded(blockX >> 4, blockZ >> 4)) {
                unavailable = true;
                return;
            }
            double localX = x - blockX;
            double localZ = z - blockZ;
            int minBlockY = Math.max(world.getMinHeight(), Location.locToBlock(area.minY()) - SUPPORT_LOOKBEHIND);
            int maxBlockY = Location.locToBlock(area.maxY());
            for (int y = minBlockY; y <= maxBlockY; y++) {
                Block support = world.getBlockAt(blockX, y, blockZ);
                if (support.getType().isAir() || isContactHazard(support)) {
                    continue;
                }
                for (BoundingBox shape : support.getCollisionShape().getBoundingBoxes()) {
                    if (localX >= shape.getMinX() && localX < shape.getMaxX()
                            && localZ >= shape.getMinZ() && localZ < shape.getMaxZ()) {
                        checkSurface(x, y + shape.getMaxY(), z, horizontalDistanceSquared);
                    }
                }
            }
        }

        private void checkSurface(double x, double feetY, double z, double horizontalDistanceSquared) {
            if (feetY < area.minY() || feetY > area.maxY()) {
                return;
            }
            double dy = feetY - preferred.getY();
            double distanceSquared = horizontalDistanceSquared + dy * dy;
            if (distanceSquared >= bestDistanceSquared) {
                return;
            }

            BoundingBox footprint = new BoundingBox(x - PLAYER_HALF_WIDTH, feetY, z - PLAYER_HALF_WIDTH,
                    x + PLAYER_HALF_WIDTH, feetY + height, z + PLAYER_HALF_WIDTH);
            if (!isFootprintLoaded(footprint)) {
                unavailable = true;
                return;
            }
            if (isSafeRespawnSpace(world, footprint)) {
                best = new Location(world, x, feetY, z, preferred.getYaw(), preferred.getPitch());
                bestDistanceSquared = distanceSquared;
            }
        }

        private boolean isFootprintLoaded(BoundingBox footprint) {
            // Include neighboring collision shapes that extend beyond their own column.
            int minX = (Location.locToBlock(footprint.getMinX()) - 1) >> 4;
            int maxX = (Location.locToBlock(Math.nextDown(footprint.getMaxX())) + 1) >> 4;
            int minZ = (Location.locToBlock(footprint.getMinZ()) - 1) >> 4;
            int maxZ = (Location.locToBlock(Math.nextDown(footprint.getMaxZ())) + 1) >> 4;
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (!world.isChunkLoaded(x, z)) {
                        return false;
                    }
                }
            }
            return true;
        }
    }
}
