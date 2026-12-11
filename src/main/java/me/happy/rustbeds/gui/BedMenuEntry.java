package me.happy.rustbeds.gui;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.models.BedData;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.RespawnAnchor;

public record BedMenuEntry(String uuid, BedData bedData, String displayName, BedStatus status,
                           long remainingCooldownSeconds, Material liveMaterial, int currentCharges, int maxCharges) {
    public static BedMenuEntry create(RustBeds plugin, String uuid, BedData bedData, int index, BedStatus status,
            long remainingCooldownSeconds, BlockData verifiedData) {
        return fromObservation(uuid, bedData, displayName(plugin, bedData, index), status,
                remainingCooldownSeconds, verifiedData);
    }

    public BedMenuEntry withObservation(BedStatus status, long remainingCooldownSeconds, BlockData verifiedData) {
        return fromObservation(uuid, bedData, displayName, status, remainingCooldownSeconds, verifiedData);
    }

    private static BedMenuEntry fromObservation(String uuid, BedData bedData, String displayName, BedStatus status,
            long remainingCooldownSeconds, BlockData verifiedData) {
        Material material = verifiedData == null ? null : verifiedData.getMaterial();
        RespawnAnchor anchor = verifiedData instanceof RespawnAnchor observed ? observed : null;
        return new BedMenuEntry(uuid, bedData, displayName, status, remainingCooldownSeconds,
                material, anchor == null ? 0 : anchor.getCharges(), anchor == null ? 0 : anchor.getMaximumCharges());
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
                || status == BedStatus.UNLOADED || status == BedStatus.UNVERIFIABLE || bedData.isRespawnAnchor();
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
