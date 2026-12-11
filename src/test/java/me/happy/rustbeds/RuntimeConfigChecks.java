package me.happy.rustbeds;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import me.happy.rustbeds.commands.RespawnMenuCommand;
import me.happy.rustbeds.utils.LegacyImportChecks;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class RuntimeConfigChecks {
    private final RustBeds plugin;
    private final Path config;
    private final String allowedWorld;
    private final String blockedWorld;
    private final String configHeader;

    private RuntimeConfigChecks(RustBeds plugin, World allowedWorld, World blockedWorld) {
        this.plugin = plugin;
        this.config = plugin.getDataFolder().toPath().resolve("config.yml");
        this.allowedWorld = allowedWorld.getName();
        this.blockedWorld = blockedWorld.getName();
        configHeader = "config-version: " + plugin.getConfig().getInt("config-version")
                + "\nupdate-checker:\n  enabled: false\n";
    }

    static void run(RustBeds plugin, World allowedWorld, World blockedWorld) throws Exception {
        var checks = new RuntimeConfigChecks(plugin, allowedWorld, blockedWorld);
        byte[] savedConfig = Files.readAllBytes(checks.config);
        String liveConfig = plugin.getConfig().saveToString();
        try {
            LegacyImportChecks.settingsReloadDiscovery(plugin, allowedWorld);
            checks.invalidReloadKeepsWorldPolicy();
            checks.bundledLanguagesLoad();
            checks.languageEntryValidation();
        } finally {
            try {
                Files.writeString(checks.config, liveConfig);
                plugin.reloadPluginSettings();
            } finally {
                Files.write(checks.config, savedConfig);
            }
        }
    }

    private void invalidReloadKeepsWorldPolicy() throws Exception {
        writePolicy("deDE", List.of(allowedWorld), List.of(blockedWorld));
        require(reloadCommand().contains("settings reloaded"), "valid restrictive config reports success");
        FileConfiguration previous = plugin.getConfig();
        require(plugin.isWorldEnabled(allowedWorld) && !plugin.isWorldEnabled(blockedWorld)
                        && "Betten".equals(plugin.getMessages("menu-title")),
                "restrictive world config and German language are active");
        checkLanguageFallback();

        assertRejected("allowlist: [\n", "line", previous);
        assertRejected("allowlist: []\nallowlist: []\n", "duplicate key", previous);
        assertRejected("allowlist: null\n", "allowlist", previous);
        assertRejected("denylist: [37]\n", "denylist", previous);
        assertRejected("bed-sharing: 'false'\n", "bed-sharing", previous);
        assertRejected("safe-location-search: 2\n", "safe-location-search", previous);
        assertRejected("safe-location-search:\n  vertical-radius-blocks: .nan\n", "vertical-radius-blocks", previous);
        assertRejected("max-beds: 54\n", "between 0 and 53", previous);
        assertRejected("bed-cooldown: 2147483648\n", "bed-cooldown", previous);
        assertRejected("straw-beds:\n  usage-mode: combined\n", "straw-beds.usage-mode", previous);
        assertRejected("straw-beds:\n  joint-use-limit: 0\n", "straw-beds.joint-use-limit", previous);
        assertRejected("straw-beds:\n  sleep-use-limit: -2\n", "straw-beds.sleep-use-limit", previous);
        assertRejected("straw-beds:\n  respawn-use-limit: 1.5\n", "straw-beds.respawn-use-limit", previous);
        assertRejected("teleport-provider: unsupported\n", "teleport-provider", previous);
        assertRejected("lang: en-US\n", "must be a bundled language code", previous);
        assertRejected("lang: zzZZ\nallowlist: []\ndenylist: []\n", "unavailable language zzZZ", previous);

        Files.delete(config);
        require(reloadCommand().contains("config.yml is missing") && !Files.exists(config),
                "missing reload file gives a repair instruction and does not install defaults");
        requireUnchanged(previous);

        writePolicy("zhCH", List.of(blockedWorld), List.of(allowedWorld));
        require(reloadCommand().contains("settings reloaded") && plugin.getConfig() != previous
                        && plugin.isWorldEnabled(blockedWorld) && !plugin.isWorldEnabled(allowedWorld)
                        && "床".equals(plugin.getMessages("menu-title")),
                "fixed config activates the new world rules and language before reporting success");
    }

    private void assertRejected(String input, String diagnostic, FileConfiguration previous) throws Exception {
        String content = configHeader + input;
        Files.writeString(config, content);
        String reply = reloadCommand();
        require(reply.contains("kept its previous settings") && reply.contains(diagnostic)
                        && !reply.contains("settings reloaded"),
                "failed reload reports " + diagnostic + " without reporting success: " + reply);
        require(Files.readString(config).equals(content), "invalid file survives for repair");
        requireUnchanged(previous);
    }

    private void requireUnchanged(FileConfiguration previous) {
        require(plugin.getConfig() == previous && plugin.isWorldEnabled(allowedWorld)
                        && !plugin.isWorldEnabled(blockedWorld)
                        && "Betten".equals(plugin.getMessages("menu-title"))
                        && "Admin spawns".equals(plugin.getMessages("admin-beds-title")),
                "failed reload preserved the active world policy, selected language and English defaults");
    }

    private void checkLanguageFallback() {
        require("Bett {1}".equals(plugin.getMessages("default-bed-name"))
                        && "Bett 7".equals(plugin.message("default-bed-name", "Bed {1}").replace("{1}", "7")),
                "selected translation keeps its placeholder for the caller");
        require("Share point".equals(plugin.message("bed-action-share", "Share bed")),
                "missing player label uses canonical English before the caller's fallback");
        require("Alex's points 2/3".equals(plugin.message("admin-beds-owner-page", "caller fallback")
                        .replace("{1}", "Alex").replace("{2}", "2").replace("{3}", "3")),
                "missing staff label keeps all English placeholders for the caller");
        require("Respawn point details".equals(plugin.message("beds-point-details", "caller fallback")),
                "missing Bedrock details title uses canonical English");
        require(plugin.getMessages("probe-unknown-key") == null
                        && (ChatColor.GREEN + "Fallback {1}").equals(
                                plugin.message("probe-unknown-key", "&aFallback {1}")),
                "unknown key uses the caller's fallback with color codes translated and placeholders intact");
    }

    private void bundledLanguagesLoad() throws Exception {
        for (var entry : Map.of("enUS", "Spawn Points", "deDE", "Betten", "frFR", "Lits", "ptBR", "Camas",
                "esES", "Camas", "ruRU", "Кровати", "svSE", "Sängar", "zhCH", "床").entrySet()) {
            writePolicy(entry.getKey(), List.of(allowedWorld), List.of(blockedWorld));
            plugin.reloadPluginSettings();
            require(entry.getValue().equals(plugin.getMessages("menu-title")), "loaded bundled " + entry.getKey());
            require("Admin spawns".equals(plugin.getMessages("admin-beds-title")),
                    "resolved English staff title with " + entry.getKey());
        }
    }

    private void languageEntryValidation() throws ReflectiveOperationException {
        // Paper loads this probe in a separate plugin class loader.
        var validation = plugin.getClass().getClassLoader().loadClass("me.happy.rustbeds.RuntimeConfigValidation");
        var readLanguage = validation.getDeclaredMethod("readLanguage", String.class, String.class);
        readLanguage.setAccessible(true);
        String resource = "languages/probe.yml";
        var messages = readLanguage.invoke(null, """
                default-bed-name: "&aBett {1}"
                admin-beds-title: "  "
                """, resource);
        require(Map.of("default-bed-name", "&aBett {1}").equals(messages),
                "language parsing preserves text and skips blank entries so English can supply them");
        assertMalformedLanguage(readLanguage, resource, "menu-title: 37\n", "text message entries");
        assertMalformedLanguage(readLanguage, resource, "menu-title: null\n", "text message entries");
        assertMalformedLanguage(readLanguage, resource, "menu-title: [Betten]\n", "text message entries");
        assertMalformedLanguage(readLanguage, resource, "37: 'Betten'\n", "text message entries");
        assertMalformedLanguage(readLanguage, resource, "menu-title: 'Betten'\nmenu-title: 'Beds'\n", "duplicate key");
        assertMalformedLanguage(readLanguage, resource, "menu-title: [\n", "Invalid YAML");
    }

    private static void assertMalformedLanguage(Method readLanguage, String resource, String content, String diagnostic)
            throws IllegalAccessException {
        try {
            readLanguage.invoke(null, content, resource);
            throw new AssertionError("Accepted malformed language text " + content);
        } catch (InvocationTargetException invocation) {
            require(invocation.getCause() instanceof IOException exception
                            && exception.getMessage().contains(resource) && exception.getMessage().contains(diagnostic),
                    "malformed language text reports " + resource + " and " + diagnostic);
        }
    }

    private void writePolicy(String language, List<String> allowlist, List<String> denylist) throws Exception {
        YamlConfiguration candidate = new YamlConfiguration();
        candidate.loadFromString(configHeader);
        candidate.set("lang", language);
        candidate.set("allowlist", allowlist);
        candidate.set("denylist", denylist);
        Files.writeString(config, candidate.saveToString());
    }

    private String reloadCommand() {
        List<String> replies = new ArrayList<>();
        var sender = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { CommandSender.class }, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> true;
                    case "sendMessage" -> {
                        replies.add(ChatColor.stripColor((String) args[0]));
                        yield null;
                    }
                    default -> throw new AssertionError("Unexpected sender call " + method.getName());
                });
        var source = (CommandSourceStack) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { CommandSourceStack.class }, (proxy, method, args) -> {
                    require(method.getName().equals("getSender"), "expected the command sender");
                    return sender;
                });
        new RespawnMenuCommand(plugin).execute(source, new String[] { "reload" });
        require(replies.size() == 1, "reload sends exactly one outcome");
        return replies.getFirst();
    }
}
