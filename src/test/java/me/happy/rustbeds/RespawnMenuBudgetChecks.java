package me.happy.rustbeds;

import me.happy.rustbeds.gui.BedMenuEntry;
import me.happy.rustbeds.gui.BedStatus;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.RespawnSafetyUtils;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class RespawnMenuBudgetChecks {
    private static final String HORIZONTAL = "safe-location-search.horizontal-radius-blocks";
    private static final String VERTICAL = "safe-location-search.vertical-radius-blocks";
    private static final String CLEARANCE = "safe-location-search.required-space-height-blocks";

    static void run(RustBeds plugin, World world) throws Exception {
        verifyBoundedSearch(plugin, world);
        verifyPageAndSelectionReads(plugin, world);
    }

    private static void verifyBoundedSearch(RustBeds plugin, World world) {
        var config = plugin.getConfig();
        Object oldHorizontal = config.get(HORIZONTAL);
        Object oldVertical = config.get(VERTICAL);
        Object oldClearance = config.get(CLEARANCE);
        try {
            config.set(HORIZONTAL, Double.NaN);
            config.set(VERTICAL, Double.POSITIVE_INFINITY);
            config.set(CLEARANCE, Double.NEGATIVE_INFINITY);
            require(plugin.getSafeLocationHorizontalRadiusBlocks() == 2
                    && plugin.getSafeLocationVerticalRadiusBlocks() == 0.5
                    && plugin.getSafeLocationRequiredSpaceHeightBlocks() == 1.8,
                    "non-finite safety settings returned to defaults");
            config.set(HORIZONTAL, Long.MAX_VALUE);
            config.set(VERTICAL, Double.MAX_VALUE);
            config.set(CLEARANCE, Double.MAX_VALUE);
            require(plugin.getSafeLocationHorizontalRadiusBlocks() == 4
                    && plugin.getSafeLocationVerticalRadiusBlocks() == 2
                    && plugin.getSafeLocationRequiredSpaceHeightBlocks() == 4,
                    "extreme safety settings clamped to documented bounds");

            var reads = new AtomicInteger();
            var air = world.getBlockAt(400, 121, 8);
            World observed = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[] {World.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "equals" -> args[0] == proxy || args[0] == world;
                        case "isChunkLoaded" -> true;
                        case "getBlockAt" -> {
                            reads.incrementAndGet();
                            yield air;
                        }
                        default -> invoke(world, method, args);
                    });
            Location point = new Location(observed, 400, 120, 8);
            Location preferred = new Location(observed, 400.5, 120, 8.5);
            var result = RespawnSafetyUtils.searchLoadedTerrain(point, preferred);
            require(result.location() == null && !result.unavailable(), "verified unsupported air is obstructed");
            require(reads.get() == 81 * 7, "maximum search read 567 support blocks in empty loaded terrain");
            plugin.getLogger().info("RESPAWN_SEARCH_BLOCK_READS=" + reads.get());
        } finally {
            config.set(HORIZONTAL, oldHorizontal);
            config.set(VERTICAL, oldVertical);
            config.set(CLEARANCE, oldClearance);
        }
    }

    private static void verifyPageAndSelectionReads(RustBeds plugin, World world) throws Exception {
        UUID playerId = UUID.randomUUID();
        Location standing = new Location(world, 408.5, 101, 8.5);
        var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> playerId;
                    case "getName" -> "MenuBudgetProbe";
                    case "getLocation" -> standing.clone();
                    case "getWorld" -> world;
                    case "getPersistentDataContainer" -> data;
                    case "getEffectivePermissions" -> Set.of();
                    case "hasPermission" -> false;
                    case "isOnline" -> true;
                    case "sendActionBar", "sendMessage" -> null;
                    default -> throw new UnsupportedOperationException(method.toString());
                });
        var anchor = world.getBlockAt(408, 100, 8);
        anchor.setType(Material.RESPAWN_ANCHOR, false);
        var charge = (RespawnAnchor) anchor.getBlockData();
        charge.setCharges(3);
        anchor.setBlockData(charge, false);
        PlayerUtils.registerRespawnPoint(player, anchor, BedData.RespawnPointType.ANCHOR);
        String primary = BedsUtils.getRespawnPointUuid(anchor);
        require(primary != null, "registered a charged test anchor");
        var points = new PlayerBedsData();
        points.getPlayerBedData().put(primary, anchorData(world, "Point 000", 408, true));
        for (int i = 1; i < 45; i++) {
            points.getPlayerBedData().put(UUID.randomUUID().toString(), anchorData(world, "Point %03d".formatted(i),
                    408, false));
        }
        require(plugin.getPlayerBedStore().savePlayerBeds(playerId, points), "saved one page of test metadata");
        var getPage = RespawnMenuHandler.class.getDeclaredMethod("getMenuPage", Player.class, int.class);
        getPage.setAccessible(true);
        var getSelected = RespawnMenuHandler.class.getDeclaredMethod("trySavedPoint", Player.class, String.class,
                boolean.class, boolean.class);
        getSelected.setAccessible(true);
        var getPrimary = RespawnMenuHandler.class.getDeclaredMethod("tryRespawnAtPrimaryBed", Player.class);
        getPrimary.setAccessible(true);

        try (var owned = new ReadCounter(plugin.getPlayerBedStore());
                var registry = new ReadCounter(plugin.getRespawnAnchorStore())) {
            List<BedMenuEntry> firstPage = entries(getPage.invoke(null, player, 0));
            require(firstPage.size() == 45 && firstPage.getFirst().currentCharges() == 3
                    && firstPage.getFirst().liveMaterial() == Material.RESPAWN_ANCHOR,
                    "verified row carried its observed charge and material");
            require(owned.count == 1 && registry.count == 45, "one page read one ownership snapshot and 45 registry rows");
            for (int i = 45; i < 90; i++) {
                points.getPlayerBedData().put(UUID.randomUUID().toString(),
                        anchorData(world, "Point %03d".formatted(i), 408, false));
            }
            int unloadedX = 1_000_008;
            points.getPlayerBedData().put(UUID.randomUUID().toString(),
                    anchorData(world, "Point 090", unloadedX, false));
            require(plugin.getPlayerBedStore().savePlayerBeds(playerId, points), "saved three pages of test metadata");
            owned.count = registry.count = 0;
            require(entries(getPage.invoke(null, player, 0)).size() == 45 && owned.count == 1 && registry.count == 45,
                    "91 points used the same budget for page one");
            plugin.getLogger().info("RESPAWN_PAGE_DB_READS=1 ownership snapshot + 45 registry queries");

            owned.count = registry.count = 0;
            var unresolved = entries(getPage.invoke(null, player, 2)).getFirst();
            require(unresolved.status() == BedStatus.UNVERIFIABLE && unresolved.liveMaterial() == null
                    && unresolved.maxCharges() == 0 && owned.count == 1 && registry.count == 0
                    && !world.isChunkLoaded(unloadedX >> 4, 0), "unloaded rows omitted live data without loading chunks");

            var config = plugin.getConfig();
            Object enabled = config.get("respawn-anchors-enabled");
            config.set("respawn-anchors-enabled", false);
            try {
                owned.count = registry.count = 0;
                getSelected.invoke(null, player, primary, false, false);
                require(owned.count == 1 && registry.count == 1, "an unavailable selection checked just its own row");
                owned.count = registry.count = 0;
                getPrimary.invoke(null, player);
                require(owned.count == 2 && registry.count == 1, "timeout checked only the primary point");
            } finally {
                config.set("respawn-anchors-enabled", enabled);
            }
        }
    }

    private static BedData anchorData(World world, String name, int x, boolean primary) {
        return new BedData(BedData.RespawnPointType.ANCHOR, name, Material.RESPAWN_ANCHOR,
                x + ":100:8", (x + 0.5) + ":101:8.5", world.getName(), 0L, primary);
    }

    @SuppressWarnings("unchecked")
    private static List<BedMenuEntry> entries(Object page) throws ReflectiveOperationException {
        var entries = page.getClass().getDeclaredMethod("entries");
        entries.setAccessible(true);
        return (List<BedMenuEntry>) entries.invoke(page);
    }

    private static Object invoke(Object receiver, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private static final class ReadCounter implements AutoCloseable {
        private final Object store;
        private final Field field;
        private final Connection connection;
        private int count;

        private ReadCounter(Object store) throws ReflectiveOperationException {
            this.store = store;
            field = store.getClass().getDeclaredField("connection");
            field.setAccessible(true);
            connection = (Connection) field.get(store);
            var counting = Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement") && args[0] instanceof String sql
                                && sql.stripLeading().startsWith("SELECT")) {
                            count++;
                        }
                        return invoke(connection, method, args);
                    });
            field.set(store, counting);
        }

        @Override
        public void close() throws IllegalAccessException {
            field.set(store, connection);
        }
    }
}
