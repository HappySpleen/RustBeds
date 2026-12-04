package me.happy.rustbeds;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import me.happy.rustbeds.commands.RespawnMenuCommand;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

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
            checks.invalidReloadKeepsWorldPolicy();
            checks.bundledLanguagesLoad();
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

        assertRejected("allowlist: [\n", "line", previous);
        assertRejected("allowlist: []\nallowlist: []\n", "duplicate key", previous);
        assertRejected("allowlist: null\n", "allowlist", previous);
        assertRejected("denylist: [37]\n", "denylist", previous);
        assertRejected("bed-sharing: 'false'\n", "bed-sharing", previous);
        assertRejected("safe-location-search: 2\n", "safe-location-search", previous);
        assertRejected("safe-location-search:\n  vertical-radius-blocks: .nan\n", "vertical-radius-blocks", previous);
        assertRejected("max-beds: 54\n", "between 0 and 53", previous);
        assertRejected("bed-cooldown: 2147483648\n", "bed-cooldown", previous);
        assertRejected("teleport-provider: unsupported\n", "teleport-provider", previous);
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
                        && !plugin.isWorldEnabled(blockedWorld) && "Betten".equals(plugin.getMessages("menu-title")),
                "failed reload preserved the active world policy and language");
    }

    private void bundledLanguagesLoad() throws Exception {
        for (var entry : Map.of("enUS", "Spawn Points", "deDE", "Betten", "frFR", "Lits", "ptBR", "Camas",
                "esES", "Camas", "ruRU", "Кровати", "svSE", "Sängar", "zhCH", "床").entrySet()) {
            writePolicy(entry.getKey(), List.of(allowedWorld), List.of(blockedWorld));
            plugin.reloadPluginSettings();
            require(entry.getValue().equals(plugin.getMessages("menu-title")), "loaded bundled " + entry.getKey());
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
