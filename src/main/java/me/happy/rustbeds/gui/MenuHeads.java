package me.happy.rustbeds.gui;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import org.bukkit.Bukkit;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.Plugin;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

public final class MenuHeads {
    private final Cache<UUID, CompletableFuture<PlayerProfile>> profiles = CacheBuilder.newBuilder()
            .maximumSize(512).expireAfterWrite(10, TimeUnit.MINUTES).build();
    private final Function<UUID, CompletableFuture<PlayerProfile>> lookup;
    private final Executor mainThread;

    public MenuHeads(Plugin plugin) {
        this(id -> Bukkit.createProfile(id).update(), task -> Bukkit.getScheduler().runTask(plugin, task));
    }

    MenuHeads(Function<UUID, CompletableFuture<PlayerProfile>> lookup, Executor mainThread) {
        this.lookup = lookup;
        this.mainThread = mainThread;
    }

    public void setHead(Inventory inventory, int slot, UUID id, ItemStack head) {
        var player = Bukkit.getPlayer(id);
        if (player != null) {
            var profile = player.getPlayerProfile();
            if (profile != null && profile.hasTextures()) {
                profiles.put(id, CompletableFuture.completedFuture(profile));
                applySkin(head, profile);
            }
            inventory.setItem(slot, head);
            return;
        }

        // Cache pending requests and misses too, so paging never starts duplicate lookups.
        var result = profiles.asMap().computeIfAbsent(id, this::resolve);
        inventory.setItem(slot, head);
        result.thenAccept(profile -> {
            // Each placeholder includes its player or invitation ID in the item data.
            if (profile != null && head.equals(inventory.getItem(slot))) {
                applySkin(head, profile);
                inventory.setItem(slot, head);
            }
        });
    }

    private CompletableFuture<PlayerProfile> resolve(UUID id) {
        try {
            return lookup.apply(id).orTimeout(30, TimeUnit.SECONDS)
                    .handleAsync((profile, error) -> error == null && profile != null
                            && id.equals(profile.getId()) && profile.hasTextures() ? profile : null, mainThread);
        } catch (RuntimeException unavailable) {
            return CompletableFuture.completedFuture(null);
        }
    }

    private static void applySkin(ItemStack head, PlayerProfile profile) {
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        meta.setPlayerProfile(profile);
        head.setItemMeta(meta);
    }
}
