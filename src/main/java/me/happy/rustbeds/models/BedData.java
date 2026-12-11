package me.happy.rustbeds.models;

import me.happy.rustbeds.utils.PointCoordinates;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import java.io.Serializable;

public class BedData implements Serializable {
    private static final long serialVersionUID = -4751385549566406619L;

    private RespawnPointType respawnPointType;
    private String bedName;
    private Material bedMaterial;
    private String bedCoords;
    private String bedSpawnCoords;
    private String bedWorld;
    private long bedCooldown = 0;
    private boolean primary;
    private String sharedByName;

    public BedData(Block bed, Player p) {
        this(bed, p, resolveType(bed));
    }

    public BedData(Block bed, Player p, RespawnPointType respawnPointType) {
        this.respawnPointType = respawnPointType;
        this.bedMaterial = bed.getType();
        this.bedCoords = PointCoordinates.fromLocation(bed.getLocation()).encodePosition();
        this.bedSpawnCoords = PointCoordinates.fromLocation(p.getLocation()).encode();
        this.bedWorld = bed.getWorld().getName();
    }

    public BedData(RespawnPointType respawnPointType, String bedName, Material bedMaterial, String bedCoords,
                   String bedSpawnCoords, String bedWorld, long bedCooldown, boolean primary) {
        this(respawnPointType, bedName, bedMaterial, bedCoords, bedSpawnCoords, bedWorld, bedCooldown, primary, null);
    }

    public BedData(RespawnPointType respawnPointType, String bedName, Material bedMaterial, String bedCoords,
                   String bedSpawnCoords, String bedWorld, long bedCooldown, boolean primary, String sharedByName) {
        this.respawnPointType = respawnPointType;
        this.bedName = bedName;
        this.bedMaterial = bedMaterial;
        this.bedCoords = bedCoords;
        this.bedSpawnCoords = bedSpawnCoords;
        this.bedWorld = bedWorld;
        this.bedCooldown = bedCooldown;
        this.primary = primary;
        this.sharedByName = normalizeSharedByName(sharedByName);
    }

    public String getBedName() {
        return bedName;
    }

    public void setBedName(String bedName) {
        this.bedName = bedName;
    }

    public Material getBedMaterial() {
        return bedMaterial;
    }

    public RespawnPointType getRespawnPointType() {
        return respawnPointType == null ? RespawnPointType.BED : respawnPointType;
    }

    public boolean isRespawnAnchor() {
        return getRespawnPointType() == RespawnPointType.ANCHOR;
    }

    public boolean usesCooldown() {
        return !isRespawnAnchor();
    }

    public boolean isStrawBed() {
        return getRespawnPointType() == RespawnPointType.STRAW_BED;
    }

    public String getBedCoords() {
        return bedCoords;
    }

    public String getBedSpawnCoords() {
        return bedSpawnCoords;
    }

    public String getBedWorld() {
        return bedWorld;
    }

    public boolean hasCustomName() {
        return bedName != null && !bedName.isBlank();
    }

    public Location getBedLocation() {
        return locationFromString(bedCoords);
    }

    public Location getSpawnLocation() {
        return locationFromString(bedSpawnCoords);
    }

    public String getSortKey() {
        if (!hasCustomName()) {
            return bedWorld + ":" + bedCoords;
        }

        String stripped = ChatColor.stripColor(bedName);
        return stripped == null ? bedName : stripped;
    }

    public String formatCoords() {
        PointCoordinates coords = PointCoordinates.decode(bedCoords);
        return coords == null || !coords.fitsBlockAddress() ? "" : "X: " + Location.locToBlock(coords.x()) + " Y: "
                + Location.locToBlock(coords.y()) + " Z: " + Location.locToBlock(coords.z());
    }

    public long getBedCooldown() {
        return bedCooldown;
    }

    public void setBedCooldown(long cooldown) {
        this.bedCooldown = cooldown;
    }

    public boolean isPrimary() {
        return primary;
    }

    public void setPrimary(boolean primary) {
        this.primary = primary;
    }

    public String getSharedByName() {
        return sharedByName;
    }

    public boolean hasSharedByName() {
        return sharedByName != null && !sharedByName.isBlank();
    }

    public void setSharedByName(String sharedByName) {
        this.sharedByName = normalizeSharedByName(sharedByName);
    }

    public void prepareForShare(String sharedByName) {
        bedName = null;
        setSharedByName(sharedByName);
    }

    public void prepareForAdminGrant() {
        bedName = null;
        setSharedByName(null);
    }

    public BedData copy() {
        return new BedData(getRespawnPointType(), bedName, bedMaterial, bedCoords, bedSpawnCoords, bedWorld,
                bedCooldown, primary, sharedByName);
    }

    public void validateForStorage() {
        if (respawnPointType == null) {
            throw new IllegalArgumentException("Missing respawn point type");
        }
        Material material = getBedMaterial();
        boolean validMaterial = material != null && switch (respawnPointType) {
            case ANCHOR -> material == Material.RESPAWN_ANCHOR;
            case STRAW_BED -> material == Material.STRAW_BED;
            case BED -> material != Material.STRAW_BED && !material.isLegacy() && Tag.BEDS.isTagged(material);
        };
        if (!validMaterial) {
            throw new IllegalArgumentException("Missing or invalid respawn point material");
        }
        if (!PointCoordinates.isWorldNameValid(getBedWorld())) {
            throw new IllegalArgumentException("Invalid respawn point world");
        }
        PointCoordinates block = PointCoordinates.decode(getBedCoords());
        if (block == null || !block.fitsBlockAddress()) {
            throw new IllegalArgumentException("Invalid block coordinates or rotation");
        }
        if (PointCoordinates.decode(getBedSpawnCoords()) == null) {
            throw new IllegalArgumentException("Invalid spawn coordinates or rotation");
        }
    }

    private Location locationFromString(String locationString) {
        PointCoordinates coordinates = PointCoordinates.decode(locationString);
        if (coordinates == null || !PointCoordinates.isWorldNameValid(bedWorld)) {
            return null;
        }
        World world = Bukkit.getWorld(bedWorld);
        return world == null ? null : coordinates.in(world);
    }

    static RespawnPointType resolveType(Block block) {
        return switch (block.getType()) {
            case RESPAWN_ANCHOR -> RespawnPointType.ANCHOR;
            case STRAW_BED -> RespawnPointType.STRAW_BED;
            default -> RespawnPointType.BED;
        };
    }

    private String normalizeSharedByName(String value) {
        if (value == null) {
            return null;
        }

        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    public enum RespawnPointType {
        BED,
        ANCHOR,
        STRAW_BED
    }
}
