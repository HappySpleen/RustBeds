package me.happy.rustbeds.gui;

import me.happy.rustbeds.RustBeds;

public enum BedStatus {
    AVAILABLE,
    COOLDOWN,
    DEPLETED,
    DISABLED,
    MISSING,
    UNLOADED,
    UNVERIFIABLE,
    OBSTRUCTED;

    public boolean isPointVerified() {
        return this != MISSING && this != UNLOADED && this != UNVERIFIABLE;
    }

    public String pointUnavailableMessage(RustBeds plugin) {
        if (this == UNVERIFIABLE || this == UNLOADED) {
            return plugin.message("respawn-menu-point-unverifiable", "This respawn point cannot be verified right now.");
        }
        return plugin.message("respawn-menu-bed-missing", "This bed no longer exists.");
    }
}
