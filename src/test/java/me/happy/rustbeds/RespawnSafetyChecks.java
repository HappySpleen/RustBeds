package me.happy.rustbeds;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Campfire;
import org.bukkit.block.data.type.Slab;
import org.bukkit.configuration.file.FileConfiguration;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;
import static me.happy.rustbeds.utils.RespawnSafetyUtils.findSafeRespawnLocation;
import static me.happy.rustbeds.utils.RespawnSafetyUtils.hasSafeRespawnLocation;

/** Exercises real collision and fluid shapes on a headless Paper server. */
final class RespawnSafetyChecks {
    private static final String HORIZONTAL = "safe-location-search.horizontal-radius-blocks";
    private static final String VERTICAL = "safe-location-search.vertical-radius-blocks";
    private static final String CLEARANCE = "safe-location-search.required-space-height-blocks";
    private static final int FLOOR = 100;

    private final World world;
    private final FileConfiguration config;

    private RespawnSafetyChecks(RustBeds plugin, World world) {
        this.world = world;
        this.config = plugin.getConfig();
    }

    static void run(RustBeds plugin, World world) {
        var checks = new RespawnSafetyChecks(plugin, world);
        FileConfiguration config = checks.config;
        Object radius = config.get(HORIZONTAL);
        Object vertical = config.get(VERTICAL);
        Object clearance = config.get(CLEARANCE);
        try {
            for (int x = 15; x <= 19; x++) {
                world.getChunkAt(x, -1);
                world.getChunkAt(x, 0);
            }
            checks.normalBedAndAnchor();
            checks.slabsAndClearance();
            checks.edgesAndRadius();
            checks.gapsAndObstructions();
            checks.fluidsAndHazards();
            checks.worldBounds();
        } finally {
            config.set(HORIZONTAL, radius);
            config.set(VERTICAL, vertical);
            config.set(CLEARANCE, clearance);
        }
    }

    private void normalBedAndAnchor() {
        search(2, 0.5, 1.8);
        Block bed = RegistrationQuotaProbe.placeBed(world, 250);
        block(251, FLOOR - 1, Material.STONE);
        Location besideBed = at(251.5, FLOOR);
        require(besideBed.equals(findSafeRespawnLocation(bed.getLocation(), besideBed)), "bed can use the floor beside it");
        Location onBed = at(250.5, FLOOR + 0.5625);
        require(onBed.equals(findSafeRespawnLocation(bed.getLocation(), onBed)), "bed shape supports standing");

        Block anchor = RegistrationQuotaProbe.placeAnchor(world, 255);
        block(256, FLOOR - 1, Material.STONE);
        Location besideAnchor = at(256.5, FLOOR);
        require(besideAnchor.equals(findSafeRespawnLocation(anchor.getLocation(), besideAnchor)),
                "anchor can use the floor beside it");
        Location onAnchor = at(255.5, FLOOR + 1);
        require(onAnchor.equals(findSafeRespawnLocation(anchor.getLocation(), onAnchor)), "anchor supports standing");
    }

    private void slabsAndClearance() {
        search(0, 0.10, 1.8);
        Block slab = block(260, FLOOR, Material.STONE_SLAB);
        Location preferred = at(260.6, FLOOR + 0.61);
        require(findSafeRespawnLocation(slab.getLocation(), preferred) == null, "surface outside the vertical range was rejected");
        config.set(VERTICAL, 0.12);
        require(at(260.6, FLOOR + 0.5).equals(findSafeRespawnLocation(slab.getLocation(), preferred)),
                "off-grid preference snapped to the slab's collision surface");

        search(0, 0, 1.5);
        Block floor = block(261, FLOOR, Material.STONE);
        setSlab(261, FLOOR + 2, Slab.Type.TOP, false);
        Location lowCeiling = at(261.5, FLOOR + 1);
        require(!hasSafeRespawnLocation(floor.getLocation(), lowCeiling), "a 1.5-block gap cannot fit a standing player");
        block(261, FLOOR + 2, Material.AIR);
        block(261, FLOOR + 3, Material.STONE);
        require(hasSafeRespawnLocation(floor.getLocation(), lowCeiling), "a two-block gap fits a standing player");
        config.set(CLEARANCE, 2.125);
        require(!hasSafeRespawnLocation(floor.getLocation(), lowCeiling), "a larger configured clearance is enforced");
    }

    private void edgesAndRadius() {
        search(0, 0, 1.8);
        Block floor = block(265, FLOOR, Material.STONE);
        Block adjacent = block(266, FLOOR + 1, Material.STONE);
        Location edge = at(265.95, FLOOR + 1);
        require(at(265.5, FLOOR + 1).equals(findSafeRespawnLocation(floor.getLocation(), edge)),
                "an adjacent column intersecting the footprint forced a centered alternative");
        adjacent.setType(Material.AIR, false);
        require(edge.equals(findSafeRespawnLocation(floor.getLocation(), edge)), "a clear edge with center support is usable");

        search(1, 0, 1.8);
        Location fractionalPoint = at(271.9, FLOOR + 1);
        block(270, FLOOR, Material.STONE);
        Location inOuterColumn = at(270.1, FLOOR + 1);
        require(inOuterColumn.equals(findSafeRespawnLocation(fractionalPoint, inOuterColumn)),
                "preferred and searched positions use the same outer column limits");
        block(270, FLOOR, Material.AIR);
        block(273, FLOOR, Material.STONE);
        require(findSafeRespawnLocation(fractionalPoint, at(273.05, FLOOR + 1)) == null,
                "standing outside the configured column range was rejected");
    }

    private void gapsAndObstructions() {
        search(0, 0.5, 1.8);
        Block lowGround = block(275, FLOOR - 2, Material.STONE);
        Location suspended = at(275.5, FLOOR + 1);
        require(findSafeRespawnLocation(lowGround.getLocation(), suspended) == null,
                "clear air over a drop did not count as footing");

        search(1, 0, 1.8);
        Block blockedFloor = block(280, FLOOR, Material.STONE);
        block(280, FLOOR + 2, Material.STONE);
        block(281, FLOOR, Material.STONE);
        Location obstructed = at(280.5, FLOOR + 1);
        require(at(281.5, FLOOR + 1).equals(findSafeRespawnLocation(blockedFloor.getLocation(), obstructed)),
                "a blocked candidate was skipped for a supported alternative");
        block(281, FLOOR + 1, Material.STONE);
        require(!hasSafeRespawnLocation(blockedFloor.getLocation(), obstructed), "fully obstructed search had no destination");

        search(0, 0, 1.8);
        Block fence = block(285, FLOOR, Material.OAK_FENCE);
        require(!hasSafeRespawnLocation(fence.getLocation(), at(285.5, FLOOR + 1)),
                "fence collision above its block prevents spawning inside the fence");
        require(hasSafeRespawnLocation(fence.getLocation(), at(285.5, FLOOR + 1.5)),
                "collision above a block can provide footing at its actual surface");
    }

    private void fluidsAndHazards() {
        search(0, 0, 1.8);
        Block floor = block(290, FLOOR, Material.STONE);
        Location destination = at(290.5, FLOOR + 1);
        for (Material material : new Material[] {Material.WATER, Material.LAVA, Material.FIRE,
                Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH, Material.COBWEB}) {
            block(290, FLOOR + 1, material);
            require(!hasSafeRespawnLocation(floor.getLocation(), destination), "rejected contact with " + material);
        }
        block(290, FLOOR + 1, Material.AIR);
        floor.setType(Material.MAGMA_BLOCK, false);
        require(!hasSafeRespawnLocation(floor.getLocation(), destination), "magma cannot support a spawn");

        Block waterloggedSlab = setSlab(291, FLOOR, Slab.Type.BOTTOM, true);
        require(!hasSafeRespawnLocation(waterloggedSlab.getLocation(), at(291.5, FLOOR + 0.5)),
                "water above a waterlogged bottom slab intersected the footprint");
        setSlab(291, FLOOR, Slab.Type.TOP, true);
        require(hasSafeRespawnLocation(waterloggedSlab.getLocation(), at(291.5, FLOOR + 1)),
                "water contained below the feet did not obstruct the footprint");

        Block campfire = block(292, FLOOR, Material.CAMPFIRE);
        double top = campfire.getCollisionShape().getBoundingBoxes().stream().mapToDouble(box -> box.getMaxY())
                .max().orElseThrow();
        Location campfireTop = at(292.5, FLOOR + top);
        require(!hasSafeRespawnLocation(campfire.getLocation(), campfireTop), "lit campfire rejected as footing");
        var unlit = (Campfire) campfire.getBlockData();
        unlit.setLit(false);
        campfire.setBlockData(unlit, false);
        require(hasSafeRespawnLocation(campfire.getLocation(), campfireTop), "unlit campfire has a usable surface");
    }

    private void worldBounds() {
        search(0, 0, 1.8);
        int top = world.getMaxHeight();
        Block floor = block(300, top - 2, Material.STONE);
        require(!hasSafeRespawnLocation(floor.getLocation(), at(300.5, top - 1)), "head cannot exceed world max height");
        require(!hasSafeRespawnLocation(floor.getLocation(), at(300.5, world.getMinHeight() - 1)),
                "feet cannot start below world min height");

        var border = world.getWorldBorder();
        Location oldCenter = border.getCenter();
        double oldSize = border.getSize();
        try {
            border.setCenter(305, 0.5);
            border.setSize(8);
            Block borderFloor = block(308, FLOOR, Material.STONE);
            Location overlapping = at(308.85, FLOOR + 1);
            require(at(308.5, FLOOR + 1).equals(findSafeRespawnLocation(borderFloor.getLocation(), overlapping)),
                    "full footprint must fit inside the world border");
            Block outside = block(309, FLOOR, Material.STONE);
            require(!hasSafeRespawnLocation(outside.getLocation(), at(309.5, FLOOR + 1)),
                    "no candidate wholly outside the world border is usable");
        } finally {
            border.setCenter(oldCenter);
            border.setSize(oldSize);
        }
    }

    private void search(int radius, double vertical, double clearance) {
        config.set(HORIZONTAL, radius);
        config.set(VERTICAL, vertical);
        config.set(CLEARANCE, clearance);
    }

    private Location at(double x, double y) {
        return new Location(world, x, y, 0.5, 143.25f, -18.5f);
    }

    private Block block(int x, int y, Material material) {
        Block block = world.getBlockAt(x, y, 0);
        block.setType(material, false);
        return block;
    }

    private Block setSlab(int x, int y, Slab.Type type, boolean waterlogged) {
        Block block = block(x, y, Material.STONE_SLAB);
        var slab = (Slab) block.getBlockData();
        slab.setType(type);
        slab.setWaterlogged(waterlogged);
        block.setBlockData(slab, false);
        return block;
    }
}
