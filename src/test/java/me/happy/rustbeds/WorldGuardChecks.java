package me.happy.rustbeds;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag;
import com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion;
import me.happy.rustbeds.utils.BedsUtils;
import org.bukkit.World;
import org.bukkit.block.Block;

import static io.papermc.paper.block.bed.BedRuleResult.TOO_MUCH_LIGHT;
import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class WorldGuardChecks {
    static void run(RustBeds plugin, World world) throws Exception {
        var regions = WorldGuard.getInstance().getPlatform().getRegionContainer().get(BukkitAdapter.adapt(world));
        var region = new ProtectedCuboidRegion("sleep_test", BlockVector3.at(708, 99, 0),
                BlockVector3.at(710, 101, 10));
        region.setFlag(Flags.BUILD, StateFlag.State.ALLOW);
        region.setFlag(Flags.SLEEP, StateFlag.State.DENY);
        regions.addRegion(region);
        plugin.getConfig().set("straw-beds.enabled", true);
        try (var actor = new InventoryDragChecks.PaperMenu(world)) {
            Block mat = StrawBedChecks.deployMat(actor.player, world, world.getClass().getMethod("getHandle").invoke(world));
            require(BedsUtils.getRespawnPointUuid(mat) == null, "sleep deny prevents automatic Straw Bed claims");
            Block headInside = RegistrationQuotaProbe.placeBed(world, 708);
            Block footInside = RegistrationQuotaProbe.placeBed(world, 711);
            for (Block bed : new Block[]{headInside, footInside, mat}) {
                RegistrationInteractionChecks.bedEnter(actor.player, bed, TOO_MUCH_LIGHT).callEvent();
                require(BedsUtils.getRespawnPointUuid(bed) == null, "sleep deny prevents daytime claims at " + bed);
            }
            region.setFlag(Flags.SLEEP, StateFlag.State.ALLOW);
            for (Block bed : new Block[]{headInside, mat}) {
                RegistrationInteractionChecks.bedEnter(actor.player, bed, TOO_MUCH_LIGHT).callEvent();
                require(BedsUtils.getRespawnPointUuid(bed) != null, "sleep allow permits a retry at " + bed);
            }
        } finally {
            regions.removeRegion(region.getId());
        }
    }
}
