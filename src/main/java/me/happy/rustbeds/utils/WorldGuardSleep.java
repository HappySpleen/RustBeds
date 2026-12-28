package me.happy.rustbeds.utils;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.flags.Flags;
import com.sk89q.worldguard.protection.flags.StateFlag;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Player;

// Loaded only when WorldGuard is enabled.
final class WorldGuardSleep {
    private WorldGuardSleep() {}

    static boolean denied(Player player, Block head) {
        var platform = WorldGuard.getInstance().getPlatform();
        var local = WorldGuardPlugin.inst().wrapPlayer(player);
        if (platform.getSessionManager().hasBypass(local, BukkitAdapter.adapt(head.getWorld()))) {
            return false;
        }

        // A bed can straddle a region boundary. Unset sleep flags permit registration.
        Block foot = head.getRelative(((Bed) head.getBlockData()).getFacing().getOppositeFace());
        var query = platform.getRegionContainer().createQuery();
        return query.queryState(BukkitAdapter.adapt(head.getLocation()), local, Flags.SLEEP) == StateFlag.State.DENY
                || query.queryState(BukkitAdapter.adapt(foot.getLocation()), local, Flags.SLEEP) == StateFlag.State.DENY;
    }
}
