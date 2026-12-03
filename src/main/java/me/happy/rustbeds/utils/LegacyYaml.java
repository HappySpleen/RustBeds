package me.happy.rustbeds.utils;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

final class LegacyYaml {
    private LegacyYaml() {
    }

    static LegacyImportResult migrate(Connection db, Path file, String marker,
            Function<Map<?, ?>, SqliteTransactions.Work<LegacyImportResult>> prepare, Runnable discard, Logger logger) {
        try {
            if (hasMarker(db, marker)) {
                return LegacyImportResult.ALREADY_IMPORTED;
            }
        } catch (SQLException | RuntimeException exception) {
            return storageFailure(file, logger, exception);
        }
        SqliteTransactions.Work<LegacyImportResult> migration;
        try {
            migration = prepare.apply(read(file));
        } catch (NoSuchFileException exception) {
            return LegacyImportResult.SOURCE_MISSING;
        } catch (CharacterCodingException exception) {
            return malformed(file, logger, exception);
        } catch (IOException exception) {
            logger.warning("Could not read legacy " + file.getFileName() + ": " + exception.getMessage());
            return LegacyImportResult.SOURCE_READ_FAILED;
        } catch (IllegalArgumentException | YAMLException exception) {
            return malformed(file, logger, exception);
        }
        try {
            return SqliteTransactions.run(db, () -> {
                if (hasMarker(db, marker)) {
                    return LegacyImportResult.ALREADY_IMPORTED;
                }
                LegacyImportResult result = migration.run();
                if (result == LegacyImportResult.IMPORTED) {
                    writeMarker(db, marker);
                }
                return result;
            }, discard, logger);
        } catch (ConflictingMapping exception) {
            return malformed(file, logger, exception);
        } catch (SQLException | RuntimeException exception) {
            return storageFailure(file, logger, exception);
        }
    }

    private static LegacyImportResult malformed(Path file, Logger logger, Exception exception) {
        logger.warning("Malformed legacy " + file.getFileName() + ": " + exception.getMessage());
        return LegacyImportResult.MALFORMED_SOURCE;
    }

    private static LegacyImportResult storageFailure(Path file, Logger logger, Exception exception) {
        logger.warning("Could not store legacy " + file.getFileName() + ": " + exception.getMessage());
        return LegacyImportResult.STORAGE_FAILED;
    }

    private static Map<?, ?> read(Path file) throws IOException {
        String contents = Files.readString(file);
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        var dumper = new DumperOptions();
        // The old writers could produce a blank document when there was nothing to save.
        if (contents.lines().allMatch(line -> line.isBlank() || line.stripLeading().startsWith("#"))) {
            return Map.of();
        }
        Object value = new Yaml(new SafeConstructor(options), new Representer(dumper), dumper, options).load(contents);
        return mapping(value, "document");
    }

    static void requireSections(Map<?, ?> root, String... names) {
        Set<String> allowed = Set.of(names);
        for (Object key : root.keySet()) {
            if (!(key instanceof String name) || !allowed.contains(name)) {
                throw new IllegalArgumentException("Unexpected section");
            }
        }
    }

    static Map<?, ?> section(Map<?, ?> root, String name) {
        return root.containsKey(name) ? mapping(root.get(name), name) : Map.of();
    }

    private static Map<?, ?> mapping(Object value, String name) {
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        throw new IllegalArgumentException(name + " must be a mapping");
    }

    static String text(Object value, String name) {
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        throw new IllegalArgumentException(name + " must be a non-blank string");
    }

    static String uuid(Object value, String name) {
        String text = text(value, name);
        if (!UUID.fromString(text).toString().equalsIgnoreCase(text)) {
            throw new IllegalArgumentException("Invalid " + name);
        }
        return text;
    }

    private static boolean hasMarker(Connection db, String marker) throws SQLException {
        try (var statement = db.prepareStatement("SELECT 1 FROM meta WHERE key = ?")) {
            statement.setString(1, marker);
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static void writeMarker(Connection db, String marker) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO meta (key, value) VALUES (?, '1')")) {
            statement.setString(1, marker);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not write legacy import marker " + marker);
            }
        }
    }

    static final class ConflictingMapping extends RuntimeException {
        ConflictingMapping(String message) {
            super(message);
        }
    }
}
