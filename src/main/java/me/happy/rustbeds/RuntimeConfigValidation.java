package me.happy.rustbeds;

import org.bukkit.configuration.ConfigurationSection;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class RuntimeConfigValidation {
    private RuntimeConfigValidation() {
    }

    static Map<?, ?> readMapping(String content, String file) throws IOException {
        // Preserve explicit nulls and flag duplicate keys before Bukkit turns the YAML into settings.
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        var dumper = new DumperOptions();
        try {
            Object value = new Yaml(new SafeConstructor(options), new Representer(dumper), dumper, options).load(content);
            if (value instanceof Map<?, ?> map && !map.isEmpty()) {
                return map;
            }
            throw new IOException(file + " must contain a non-empty YAML mapping");
        } catch (MarkedYAMLException exception) {
            var mark = exception.getProblemMark();
            String location = mark == null ? "" : " near line " + (mark.getLine() + 1)
                    + ", column " + (mark.getColumn() + 1);
            String problem = exception.getProblem();
            throw new IOException("Invalid YAML in " + file + location
                    + (problem == null ? "" : ". " + problem), exception);
        } catch (YAMLException exception) {
            throw new IOException("Invalid YAML in " + file + ". See the server log for details", exception);
        }
    }

    static Map<String, String> readLanguage(String content, String file) throws IOException {
        Map<String, String> messages = new HashMap<>();
        for (var entry : readMapping(content, file).entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String value)) {
                throw new IOException(file + " must contain text message entries");
            }
            if (!value.isBlank()) {
                messages.put(key, value);
            }
        }
        return messages;
    }

    static void validateTypes(Map<?, ?> supplied, ConfigurationSection template) throws IOException {
        for (Object key : supplied.keySet()) {
            if (key instanceof String path && path.contains(".") && template.contains(path)) {
                throw new IOException("Use nested YAML sections for " + path + " in config.yml");
            }
        }
        for (var entry : template.getValues(false).entrySet()) {
            String key = entry.getKey();
            if (!supplied.containsKey(key)) {
                continue;
            }
            String path = template.getCurrentPath().isEmpty() ? key : template.getCurrentPath() + "." + key;
            Object value = supplied.get(key);
            switch (entry.getValue()) {
                case ConfigurationSection section -> {
                    require(value instanceof Map<?, ?>, path, "a YAML mapping");
                    validateTypes((Map<?, ?>) value, section);
                }
                case Boolean ignored -> require(value instanceof Boolean, path, "a boolean (true or false)");
                case Integer ignored -> require(isInteger(value), path, "a whole number");
                case Number ignored -> require(value instanceof Number, path, "a number");
                case String ignored -> require(value instanceof String, path, "a string");
                case List<?> ignored -> require(value instanceof List<?> list
                                && list.stream().allMatch(item -> item instanceof String name && !name.isBlank()),
                        path, "a list of non-blank world names");
                default -> throw new IllegalStateException("Unexpected bundled configuration value at " + path);
            }
        }
    }

    static void validateBounds(ConfigurationSection config) throws IOException {
        integerRange(config, "max-beds", 0, 53);
        integerRange(config, "bed-cooldown", 0, Integer.MAX_VALUE);
        integerRange(config, "straw-beds.max-beds", 0, 53);
        integerRange(config, "straw-beds.bed-cooldown", 0, Integer.MAX_VALUE);
        requireChoice(config, "straw-beds.usage-mode", "joint", "separate");
        useLimit(config, "straw-beds.sleep-use-limit");
        useLimit(config, "straw-beds.respawn-use-limit");
        useLimit(config, "straw-beds.joint-use-limit");
        integerRange(config, "respawn-menu-open-delay-ticks", 0, Integer.MAX_VALUE);
        integerRange(config, "offline-respawn-point-destroyed-message-delay-ticks", 0, Integer.MAX_VALUE);
        integerRange(config, "respawn-menu-timeout-seconds", 0, Integer.MAX_VALUE);
        integerRange(config, "share-invite-expiry-seconds", 1, Integer.MAX_VALUE);
        integerRange(config, "backups.database.backup-interval-days", 0, Integer.MAX_VALUE);
        integerRange(config, "backups.database.max-scheduled-backups", 1, Integer.MAX_VALUE);
        integerRange(config, "audit-log.coordinate-decimals", 0, 6);
        integerRange(config, "audit-log.retention-days", 1, Integer.MAX_VALUE);
        integerRange(config, "safe-location-search.horizontal-radius-blocks", 0, 4);
        numberRange(config, "safe-location-search.vertical-radius-blocks", 0.0, 2.0);
        numberRange(config, "safe-location-search.required-space-height-blocks", 1.8, 4.0);
        requireChoice(config, "audit-log.format", "readable", "json", "jsonl", "json-lines", "logfmt");
        requireChoice(config, "teleport-provider", "vanilla", "multiverse");
    }

    private static boolean isInteger(Object value) {
        return value instanceof Integer || value instanceof Long || value instanceof BigInteger;
    }

    private static void useLimit(ConfigurationSection config, String path) throws IOException {
        Object value = config.get(path);
        require(isInteger(value) && (((Number) value).doubleValue() == -1
                        || inRange((Number) value, 1, Integer.MAX_VALUE)),
                path, "-1 (unlimited) or a positive whole number up to " + Integer.MAX_VALUE);
    }

    private static void integerRange(ConfigurationSection config, String path, int min, int max) throws IOException {
        Object value = config.get(path);
        require(isInteger(value) && inRange((Number) value, min, max), path,
                "a whole number between " + min + " and " + max);
    }

    private static void numberRange(ConfigurationSection config, String path, double min, double max) throws IOException {
        require(config.get(path) instanceof Number number && inRange(number, min, max), path,
                "a finite number between " + min + " and " + max);
    }

    private static boolean inRange(Number number, double min, double max) {
        double value = number.doubleValue();
        return value >= min && value <= max;
    }

    private static void requireChoice(ConfigurationSection config, String path, String... allowed) throws IOException {
        require(config.get(path) instanceof String value
                        && List.of(allowed).contains(value.trim().toLowerCase(Locale.ROOT)),
                path, "one of " + String.join(", ", allowed));
    }

    private static void require(boolean valid, String path, String expected) throws IOException {
        if (!valid) {
            throw new IOException(path + " in config.yml must be " + expected);
        }
    }
}
