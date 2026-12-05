package me.happy.rustbeds;

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent;
import me.happy.rustbeds.utils.PlayerUtils;
import org.bukkit.ChatColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerSpawnChangeEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.java.JavaPlugin;
import testsupport.floodgate.FormProbeProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Exercises Paper's native spawn dispatcher and the installed RustBeds handlers. */
@SuppressWarnings("removal") // Observe the legacy event while Paper 26.3 still dispatches it.
final class SpawnEventOrderingChecks implements Listener {
    private final List<String> trace = new ArrayList<>();
    private Player player;
    private Object channel;
    private boolean denyBed;
    private boolean denyAnchor;

    static void run(JavaPlugin probe, RustBeds plugin, World world) throws Exception {
        var checks = new SpawnEventOrderingChecks();
        var forms = (FormProbeProvider) Bukkit.getPluginManager().getPlugin("floodgate");
        World nether = Bukkit.getWorlds().stream()
                .filter(candidate -> candidate.getEnvironment() == World.Environment.NETHER)
                .findFirst().orElseThrow();
        long originalTime = world.getTime();
        Bukkit.getPluginManager().registerEvents(checks, probe);
        try {
            world.setTime(1000);
            for (boolean bedrock : List.of(false, true)) {
                int x = bedrock ? 424 : 416;
                String edition = bedrock ? "Floodgate fixture" : "Java";
                Block bed = RegistrationQuotaProbe.placeBed(world, x);
                Block oldBed = RegistrationQuotaProbe.placeBed(world, x + 3);
                checks.preparePlayer(plugin, forms, bed, bedrock);
                checks.player.setRespawnLocation(oldBed.getLocation(), false);

                checks.denyBed = true;
                checks.checkDaytimeBed(probe, edition + " protected daytime bed", bed, oldBed, 0, 0);
                checks.denyBed = false;
                checks.checkDaytimeBed(probe, edition + " daytime bed", bed, oldBed, 1, 1);
                checks.checkDaytimeBed(probe, edition + " repeat daytime bed", bed, oldBed, 1, 0);

                Block anchor = RegistrationQuotaProbe.placeAnchor(nether, x);
                var data = (RespawnAnchor) anchor.getBlockData();
                data.setCharges(1);
                anchor.setBlockData(data, false);
                checks.preparePlayer(plugin, forms, anchor, bedrock);
                checks.player.setRespawnLocation(oldBed.getLocation(), false);
                checks.denyAnchor = true;
                checks.checkAnchor(probe, edition + " late-denied anchor", anchor, oldBed, 0, 0);
                checks.denyAnchor = false;
                checks.checkAnchor(probe, edition + " allowed anchor", anchor, oldBed, 1, 1);
                checks.checkAnchor(probe, edition + " repeat anchor", anchor, oldBed, 1, 0);
            }
        } finally {
            HandlerList.unregisterAll(checks);
            world.setTime(originalTime);
            checks.closeChannel();
        }
    }

    private void checkDaytimeBed(JavaPlugin probe, String scenario, Block bed, Block oldBed, int count, int notices)
            throws Exception {
        trace.clear();
        require(!player.sleep(bed.getLocation(), false), scenario + " should refuse sleep");
        verify(probe, scenario, oldBed, count, notices, List.of("legacy BED cancelled=true",
                "supported BED cancelled=true", "final BED cancelled=true notify=false",
                "bed-enter " + (denyBed ? "DENY" : "DEFAULT")));
    }

    private void checkAnchor(JavaPlugin probe, String scenario, Block anchor, Block oldBed, int count, int notices)
            throws Exception {
        trace.clear();
        RegistrationInteractionChecks.anchorClick(player, anchor, EquipmentSlot.HAND).callEvent();
        useAnchor(anchor);
        verify(probe, scenario, oldBed, count, notices, List.of("legacy RESPAWN_ANCHOR cancelled=false",
                "supported RESPAWN_ANCHOR cancelled=false", "final RESPAWN_ANCHOR cancelled=true notify=" + denyAnchor));
    }

    private void verify(JavaPlugin probe, String scenario, Block oldBed, int count, int notices, List<String> expected)
            throws Exception {
        Location savedSpawn = player.getRespawnLocation(false);
        int registrations = PlayerUtils.getPlayerBedsCount(player);
        List<String> messages = readSystemMessages();
        probe.getLogger().info(scenario + " " + trace + " saved spawn=" + savedSpawn + " registrations=" + registrations
                + " system messages=" + messages);
        require(trace.equals(expected), scenario + " expected " + expected + ", got " + trace);
        require(savedSpawn != null && savedSpawn.getBlock().equals(oldBed), scenario + " changed the old spawn");
        require(registrations == count, scenario + " expected " + count + " registrations");
        require(messages.stream().noneMatch(message -> message.contains("block.minecraft.set_spawn")
                        || message.equalsIgnoreCase("Respawn point set")), scenario + " sent a vanilla spawn notification");
        require(messages.size() == notices, scenario + " expected " + notices + " registration notices");
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onUncancelledLegacyBed(PlayerSpawnChangeEvent event) {
        if (event.getPlayer() == player && event.getCause() == PlayerSpawnChangeEvent.Cause.BED) {
            trace.add("uncancelled legacy BED listener ran");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLegacySpawn(PlayerSpawnChangeEvent event) {
        if (event.getPlayer() == player) {
            trace.add("legacy " + event.getCause() + " cancelled=" + event.isCancelled());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onSupportedSpawn(PlayerSetSpawnEvent event) {
        if (event.getPlayer() == player) {
            trace.add("supported " + event.getCause() + " cancelled=" + event.isCancelled());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void protectAnchor(PlayerSetSpawnEvent event) {
        if (event.getPlayer() == player && denyAnchor && event.getCause() == PlayerSetSpawnEvent.Cause.RESPAWN_ANCHOR) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onFinalSpawn(PlayerSetSpawnEvent event) {
        if (event.getPlayer() == player) {
            trace.add("final " + event.getCause() + " cancelled=" + event.isCancelled()
                    + " notify=" + event.willNotifyPlayer());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void protectBed(PlayerBedEnterEvent event) {
        if (event.getPlayer() == player && denyBed) {
            event.setUseBed(Event.Result.DENY);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBedEnter(PlayerBedEnterEvent event) {
        if (event.getPlayer() == player) {
            trace.add("bed-enter " + event.useBed());
        }
    }

    // The test Maven classpath contains the Paper API only. Keep the server internals in this fixture.
    private void preparePlayer(RustBeds plugin, FormProbeProvider forms, Block block, boolean bedrock)
            throws Exception {
        closeChannel();
        Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
        Object level = block.getWorld().getClass().getMethod("getHandle").invoke(block.getWorld());
        Class<?> profile = Class.forName("com.mojang.authlib.GameProfile");
        Object identity = profile.getConstructor(UUID.class, String.class).newInstance(UUID.randomUUID(), "SpawnProbe");
        Class<?> info = Class.forName("net.minecraft.server.level.ClientInformation");
        Class<?> serverPlayer = Class.forName("net.minecraft.server.level.ServerPlayer");
        Object handle = serverPlayer.getConstructor(Class.forName("net.minecraft.server.MinecraftServer"),
                        Class.forName("net.minecraft.server.level.ServerLevel"), profile, info)
                .newInstance(server, level, identity, info.getMethod("createDefault").invoke(null));
        serverPlayer.getMethod("setPos", double.class, double.class, double.class)
                .invoke(handle, block.getX() + 0.5, (double) block.getY(), block.getZ() + 1.5);
        Class<?> connection = Class.forName("net.minecraft.network.Connection");
        Class<?> packetFlow = Class.forName("net.minecraft.network.protocol.PacketFlow");
        Object transport = connection.getConstructor(packetFlow).newInstance(packetFlow.getField("SERVERBOUND").get(null));
        channel = Class.forName("io.netty.channel.embedded.EmbeddedChannel").getConstructor().newInstance();
        connection.getField("channel").set(transport, channel);
        Class<?> cookie = Class.forName("net.minecraft.server.network.CommonListenerCookie");
        Object listenerCookie = cookie.getMethod("createInitial", profile, boolean.class).invoke(null, identity, false);
        Class.forName("net.minecraft.server.network.ServerGamePacketListenerImpl")
                .getConstructor(Class.forName("net.minecraft.server.MinecraftServer"), connection, serverPlayer, cookie)
                .newInstance(server, transport, handle, listenerCookie);
        player = (Player) serverPlayer.getMethod("getBukkitEntity").invoke(handle);
        if (bedrock) {
            forms.connect(player.getUniqueId());
        }
        require(plugin.getBedrockMenus().isBedrockPlayer(player) == bedrock, "expected Floodgate identity " + bedrock);
    }

    private void closeChannel() throws Exception {
        if (channel != null) {
            channel.getClass().getMethod("finishAndReleaseAll").invoke(channel);
            channel = null;
        }
    }

    private List<String> readSystemMessages() throws Exception {
        Class<?> component = Class.forName("net.minecraft.network.chat.Component");
        Class<?> systemChat = Class.forName("net.minecraft.network.protocol.game.ClientboundSystemChatPacket");
        var packets = (Queue<?>) channel.getClass().getMethod("outboundMessages").invoke(channel);
        List<String> messages = new ArrayList<>();
        for (Object packet : packets) {
            if (systemChat.isInstance(packet)) {
                Object content = systemChat.getMethod("content").invoke(packet);
                messages.add(ChatColor.stripColor((String) component.getMethod("getString").invoke(content)));
            }
        }
        packets.clear();
        return messages;
    }

    private void useAnchor(Block anchor) throws Exception {
        Object handle = player.getClass().getMethod("getHandle").invoke(player);
        Object level = anchor.getWorld().getClass().getMethod("getHandle").invoke(anchor.getWorld());
        Class<?> position = Class.forName("net.minecraft.core.BlockPos");
        Object coordinates = position.getConstructor(int.class, int.class, int.class)
                .newInstance(anchor.getX(), anchor.getY(), anchor.getZ());
        Object state = level.getClass().getMethod("getBlockState", position).invoke(level, coordinates);
        Object block = state.getClass().getMethod("getBlock").invoke(state);
        var use = block.getClass().getDeclaredMethod("useWithoutItem",
                Class.forName("net.minecraft.world.level.block.state.BlockState"),
                Class.forName("net.minecraft.world.level.Level"), position,
                Class.forName("net.minecraft.world.entity.player.Player"),
                Class.forName("net.minecraft.world.phys.BlockHitResult"));
        use.setAccessible(true);
        use.invoke(block, state, level, coordinates, handle, null);
    }
}
