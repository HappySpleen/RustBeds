package me.happy.rustbeds.utils;

public enum LegacyImportResult {
    IMPORTED,
    ALREADY_IMPORTED,
    SOURCE_MISSING,
    MALFORMED_SOURCE,
    SOURCE_READ_FAILED,
    STORAGE_FAILED;

    public boolean failed() {
        return this == MALFORMED_SOURCE || this == SOURCE_READ_FAILED || this == STORAGE_FAILED;
    }
}
