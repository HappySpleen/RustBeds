package me.happy.rustbeds.gui;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.utils.BedBlockStore.StrawBedUses;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.RespawnAnchor;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;
import java.util.logging.Level;

import static me.happy.rustbeds.utils.BedsUtils.waitForPointPresence;
import static me.happy.rustbeds.utils.BedsUtils.waitForRespawnArea;

public record BedMenuEntry(String uuid, BedData bedData, String displayName, BedStatus status,
                           long remainingCooldownSeconds, Material liveMaterial, int currentCharges, int maxCharges,
                           StrawBedUses strawUses) {
    public static BedMenuEntry create(RustBeds plugin, String uuid, BedData bedData, int index, BedStatus status,
            long remainingCooldownSeconds, BlockData verifiedData, StrawBedUses strawUses) {
        return fromObservation(uuid, bedData, displayName(plugin, bedData, index), status,
                remainingCooldownSeconds, verifiedData, strawUses);
    }

    public BedMenuEntry withObservation(BedStatus status, long remainingCooldownSeconds, BlockData verifiedData,
            StrawBedUses strawUses) {
        return fromObservation(uuid, bedData, displayName, status, remainingCooldownSeconds, verifiedData, strawUses);
    }

    public BedMenuEntry withStrawUses(BedStatus status, StrawBedUses strawUses) {
        return new BedMenuEntry(uuid, bedData, displayName, status, remainingCooldownSeconds,
                liveMaterial, currentCharges, maxCharges, strawUses);
    }

    public static StrawBedUses observeStrawUses(RustBeds plugin, String uuid, BedData point, Material verifiedMaterial) {
        if (!point.isStrawBed() || verifiedMaterial != Material.STRAW_BED) {
            return null;
        }
        try {
            return plugin.getPlayerBedStore().readStrawBedUses(uuid);
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.FINE, "Could not read Straw Bed uses for " + uuid, exception);
            return null;
        }
    }

    private static BedMenuEntry fromObservation(String uuid, BedData bedData, String displayName, BedStatus status,
            long remainingCooldownSeconds, BlockData verifiedData, StrawBedUses strawUses) {
        Material material = verifiedData == null ? null : verifiedData.getMaterial();
        RespawnAnchor anchor = verifiedData instanceof RespawnAnchor observed ? observed : null;
        return new BedMenuEntry(uuid, bedData, displayName, status, remainingCooldownSeconds,
                material, anchor == null ? 0 : anchor.getCharges(), anchor == null ? 0 : anchor.getMaximumCharges(),
                strawUses);
    }

    /** Observe each visible point while Paper still holds its asynchronously loaded chunk. */
    public static boolean waitForVisiblePoints(List<BedMenuEntry> entries, boolean checkLanding, BooleanSupplier current,
            UnaryOperator<BedMenuEntry> inspect, Runnable render) {
        List<CompletableFuture<Void>> loads = new ArrayList<>();
        for (int slot = 0; slot < entries.size(); slot++) {
            var entry = entries.get(slot);
            if (entry.status() != BedStatus.UNLOADED || (!checkLanding && entry.liveMaterial() != null)) {
                continue;
            }
            int index = slot;
            var loaded = new CompletableFuture<Void>();
            Runnable observe = () -> {
                entries.set(index, inspect.apply(entry));
                loaded.complete(null);
            };
            if (checkLanding ? waitForRespawnArea(entry.bedData(), current, observe)
                    : waitForPointPresence(entry.bedData(), current, observe)) {
                loads.add(loaded);
            } else {
                observe.run();
            }
        }
        if (loads.isEmpty()) {
            return false;
        }
        CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).thenRun(() -> {
            if (current.getAsBoolean()) {
                render.run();
            }
        });
        return true;
    }

    public Material displayMaterial() {
        return switch (status) {
            case COOLDOWN -> Material.CLOCK;
            case DEPLETED, DISABLED, MISSING, UNVERIFIABLE, OBSTRUCTED -> Material.BARRIER;
            case AVAILABLE, UNLOADED -> liveMaterial == null ? bedData.getBedMaterial() : liveMaterial;
        };
    }

    public Material managementMaterial() {
        return liveMaterial == null ? displayMaterial() : liveMaterial;
    }

    public boolean canVerifyPoint() {
        if (status.isPointVerified()) {
            return true;
        }
        var location = bedData.getBedLocation();
        return (status == BedStatus.UNLOADED || status == BedStatus.UNVERIFIABLE)
                && location != null && location.isWorldLoaded();
    }

    public int displayAmount() {
        return Math.max(1, currentCharges);
    }

    public boolean hasDynamicDisplay() {
        return status == BedStatus.COOLDOWN || status == BedStatus.OBSTRUCTED
                || status == BedStatus.UNLOADED || status == BedStatus.UNVERIFIABLE || bedData.isRespawnAnchor()
                || bedData.isStrawBed();
    }

    private static String displayName(RustBeds plugin, BedData bedData, int index) {
        if (bedData.hasCustomName()) {
            return bedData.getBedName();
        }
        if (bedData.isStrawBed()) {
            return plugin.message("default-straw-bed-name", "Straw Bed {1}").replace("{1}", Integer.toString(index));
        }

        return plugin.message(bedData.isRespawnAnchor() ? "default-anchor-name" : "default-bed-name",
                        bedData.isRespawnAnchor() ? "Respawn Anchor {1}" : "Bed {1}")
                .replace("{1}", Integer.toString(index));
    }
}
