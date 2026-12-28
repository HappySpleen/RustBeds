package me.happy.rustbeds;

import com.destroystokyo.paper.profile.PlayerProfile;
import me.happy.rustbeds.gui.BedMenuEntry;
import me.happy.rustbeds.gui.MenuHeads;
import me.happy.rustbeds.gui.RespawnMenuHolder;
import me.happy.rustbeds.gui.BedStatus;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.RespawnMenuHandler;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.BedsUtils;
import me.happy.rustbeds.utils.PluginKeys;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.RespawnSafetyUtils;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class RespawnMenuBudgetChecks {
    private static final String HORIZONTAL = "safe-location-search.horizontal-radius-blocks";
    private static final String VERTICAL = "safe-location-search.vertical-radius-blocks";
    private static final String CLEARANCE = "safe-location-search.required-space-height-blocks";

    static void run(RustBeds plugin, World world) throws Exception {
        verifyOfflineHeads();
        verifyBoundedSearch(plugin, world);
        verifyPageAndSelectionReads(plugin, world);
        verifyKnownPlayerReads(plugin, world);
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
        var openInventory = new Inventory[1];
        InventoryView view = (InventoryView) Proxy.newProxyInstance(InventoryView.class.getClassLoader(),
                new Class<?>[] {InventoryView.class}, (proxy, method, args) -> openInventory[0]);
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> playerId;
                    case "getName" -> "MenuBudgetProbe";
                    case "getLocation" -> standing.clone();
                    case "getWorld" -> world;
                    case "getPersistentDataContainer" -> data;
                    case "getEffectivePermissions" -> Set.of();
                    case "hasPermission" -> false;
                    case "isOnline", "isConnected" -> true;
                    case "getOpenInventory" -> view;
                    case "openInventory" -> {
                        openInventory[0] = (Inventory) args[0];
                        yield view;
                    }
                    case "closeInventory" -> {
                        openInventory[0] = null;
                        yield null;
                    }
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
        String secondPoint = UUID.randomUUID().toString();
        for (int i = 1; i < 45; i++) {
            String id = i == 1 ? secondPoint : UUID.randomUUID().toString();
            points.getPlayerBedData().put(id, anchorData(world, "Point %03d".formatted(i),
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
        var getOwnerPage = AdminBedsMenuHandler.class.getDeclaredMethod("getOwnerBedPage", OfflinePlayer.class, int.class);
        getOwnerPage.setAccessible(true);
        var getOwnerEntry = AdminBedsMenuHandler.class.getDeclaredMethod("getOwnerBedEntry", OfflinePlayer.class,
                String.class);
        getOwnerEntry.setAccessible(true);

        try (var owned = new ReadCounter(plugin.getPlayerBedStore());
                var registry = new ReadCounter(plugin.getRespawnAnchorStore())) {
            List<BedMenuEntry> firstPage = entries(getPage.invoke(null, player, 0));
            require(firstPage.size() == 45 && firstPage.getFirst().currentCharges() == 3
                    && firstPage.getFirst().liveMaterial() == Material.RESPAWN_ANCHOR,
                    "verified row carried its observed charge and material");
            require(owned.count == 1 && registry.count == 45, "one page read one ownership snapshot and 45 registry rows");
            owned.count = registry.count = 0;
            require(entries(getOwnerPage.invoke(null, player, 0)).size() == 45
                    && owned.count == 2 && registry.count == 45,
                    "staff page read one ownership snapshot after checking the legacy marker");
            for (int i = 45; i < 90; i++) {
                points.getPlayerBedData().put(UUID.randomUUID().toString(),
                        anchorData(world, "Point %03d".formatted(i), 408, false));
            }
            int unloadedX = 1_000_008;
            String coldId = UUID.randomUUID().toString();
            points.getPlayerBedData().put(coldId, anchorData(world, "Point 090", unloadedX, false));
            require(plugin.getPlayerBedStore().savePlayerBeds(playerId, points), "saved three pages of test metadata");
            owned.count = registry.count = 0;
            require(entries(getPage.invoke(null, player, 0)).size() == 45 && owned.count == 1 && registry.count == 45,
                    "91 points used the same budget for page one");
            plugin.getLogger().info("RESPAWN_PAGE_DB_READS=1 ownership snapshot + 45 registry queries");

            owned.count = registry.count = 0;
            var unresolved = entries(getPage.invoke(null, player, 2)).getFirst();
            require(unresolved.status() == BedStatus.UNLOADED && unresolved.canVerifyPoint()
                    && unresolved.liveMaterial() == null
                    && unresolved.maxCharges() == 0 && owned.count == 1 && registry.count == 0
                    && !world.isChunkLoaded(unloadedX >> 4, 0), "unloaded rows omitted live data without loading chunks");

            for (int page = 0; page < 2; page++) {
                owned.count = registry.count = 0;
                var staffPage = entries(getOwnerPage.invoke(null, player, page));
                require(staffPage.size() == 45 && staffPage.getFirst().displayName().equals("Point %03d".formatted(page * 45))
                                && owned.count == 2 && registry.count == 45,
                        "staff page reads scaled with the visible slots and kept global ordering");
            }
            owned.count = registry.count = 0;
            var coldPage = entries(getOwnerPage.invoke(null, player, 2)).getFirst();
            require(coldPage.uuid().equals(coldId) && coldPage.status() == BedStatus.UNLOADED
                            && coldPage.displayMaterial() == Material.RESPAWN_ANCHOR && coldPage.canVerifyPoint() && coldPage.liveMaterial() == null
                            && owned.count == 2 && registry.count == 0 && !world.isChunkLoaded(unloadedX >> 4, 0),
                    "cold staff page had a retryable row without a registry query or chunk load");

            owned.count = registry.count = 0;
            var selected = (BedMenuEntry) getOwnerEntry.invoke(null, player, primary);
            require(selected.uuid().equals(primary) && selected.currentCharges() == 3
                            && owned.count == 2 && registry.count == 1,
                    "staff preview read only the selected named ownership and registry rows");
            owned.count = registry.count = 0;
            var cold = (BedMenuEntry) getOwnerEntry.invoke(null, player, coldId);
            require(cold.status() == BedStatus.UNLOADED && cold.liveMaterial() == null && registry.count == 0
                            && owned.count == 2 && !world.isChunkLoaded(unloadedX >> 4, 0),
                    "staff preview did not load its selected cold chunk");
            plugin.getLogger().info("ADMIN_PAGE_DB_READS=1 legacy marker + 1 snapshot + 45 registry queries");

            var store = plugin.getPlayerBedStore();
            owned.count = owned.selectedReads = owned.writes = owned.writtenRows = registry.count = 0;
            require(store.renameOwnedPoint(playerId, secondPoint, "Budget rename") != null
                            && owned.count == 1 && owned.selectedReads == 1 && owned.writes == 1
                            && owned.writtenRows == 1 && registry.count == 0,
                    "rename reads one selected row and writes that row once with 91 saved points");

            owned.count = owned.selectedReads = owned.writes = owned.writtenRows = 0;
            require(store.setPrimaryPoint(playerId, secondPoint) && owned.count == 1 && owned.selectedReads == 0
                            && owned.writes == 2 && owned.writtenRows == 2 && registry.count == 0,
                    "setting primary reads one ownership snapshot and writes only the two changed flags");
            owned.writes = owned.writtenRows = 0;
            require(store.setPrimaryPoint(playerId, secondPoint) && owned.writes == 0 && owned.writtenRows == 0,
                    "setting the same primary does not execute any writes");
            require(store.setPrimaryPoint(playerId, primary), "restored the live primary for timeout");
            plugin.getLogger().info("RESPAWN_POINT_EDIT_DB_WRITES=1 rename + 2 primary flag updates");

            var config = plugin.getConfig();
            Object enabled = config.get("respawn-anchors-enabled");
            config.set("respawn-anchors-enabled", false);
            try {
                owned.count = registry.count = 0;
                getSelected.invoke(null, player, primary, false, false);
                require(owned.count == 1 && registry.count == 1, "an unavailable selection checked just its own row");
                owned.count = owned.writes = registry.count = 0;
                getPrimary.invoke(null, player);
                require(owned.count == 2 && registry.count == 1 && owned.writes == 0,
                        "timeout checked only the primary point without writing");
            } finally {
                config.set("respawn-anchors-enabled", enabled);
            }
            verifyListRefresh(plugin, world, player, points, openInventory, owned, registry);
        }
    }

    // Keep synthetic UUIDs off Mojang's service while exercising Paper's asynchronous update.
    static void installLocalProfiles(RustBeds plugin) throws Exception {
        var field = RustBeds.class.getDeclaredField("menuHeads");
        field.setAccessible(true);
        field.set(plugin, menuHeads(id -> testProfile(id).update(), task -> Bukkit.getScheduler().runTask(plugin, task)));
    }

    private static MenuHeads menuHeads(Function<UUID, CompletableFuture<PlayerProfile>> lookup, Executor executor)
            throws Exception {
        var constructor = MenuHeads.class.getDeclaredConstructor(Function.class, Executor.class);
        constructor.setAccessible(true);
        return constructor.newInstance(lookup, executor);
    }

    private static PlayerProfile testProfile(UUID id) {
        var profile = Bukkit.createProfile(id, "SkinTest");
        var textures = profile.getTextures();
        try {
            textures.setSkin(URI.create("https://textures.minecraft.net/texture/" + "a".repeat(64)).toURL());
        } catch (java.net.MalformedURLException invalid) {
            throw new AssertionError(invalid);
        }
        profile.setTextures(textures);
        return profile;
    }

    private static void verifyOfflineHeads() throws Exception {
        UUID id = UUID.randomUUID();
        var ownerItem = AdminBedsMenuHandler.class.getDeclaredMethod("createOwnerItem", OfflinePlayer.class, int.class);
        ownerItem.setAccessible(true);
        var head = (ItemStack) ownerItem.invoke(null, Bukkit.getOfflinePlayer(id), 1);
        var response = new CompletableFuture<PlayerProfile>();
        var calls = new AtomicInteger();
        Function<UUID, CompletableFuture<PlayerProfile>> lookup = key -> {
            calls.incrementAndGet();
            return key.equals(id) ? response : CompletableFuture.failedFuture(new IllegalStateException());
        };
        var heads = menuHeads(lookup, Runnable::run);
        var menu = Bukkit.createInventory(null, 9);
        heads.setHead(menu, 0, id, head.clone());
        heads.setHead(menu, 1, id, head.clone());
        require(!((SkullMeta) menu.getItem(0).getItemMeta()).hasOwner() && calls.get() == 1,
                "pending offline heads share one lookup and start with a default head");
        var other = UUID.randomUUID();
        var replacement = (ItemStack) ownerItem.invoke(null, Bukkit.getOfflinePlayer(other), 1);
        heads.setHead(menu, 1, other, replacement.clone());
        response.complete(testProfile(id));
        var meta = (SkullMeta) menu.getItem(0).getItemMeta();
        require(meta.getPlayerProfile() != null && meta.getPlayerProfile().hasTextures()
                        && id.toString().equals(meta.getPersistentDataContainer().get(PluginKeys.adminOwner(),
                                PersistentDataType.STRING)),
                "resolved offline skin keeps the owner action");
        heads.setHead(menu, 2, id, head.clone());
        heads.setHead(menu, 3, other, replacement.clone());
        require(calls.get() == 2 && menu.getItem(0).equals(menu.getItem(2))
                        && replacement.equals(menu.getItem(1)) && replacement.equals(menu.getItem(3)),
                "success and failure are cached and late skins cannot replace another player");
    }

    private static BedStatus menuStatus(ItemStack item) {
        return BedStatus.valueOf(item.getItemMeta().getPersistentDataContainer()
                .get(PluginKeys.menuStatus(), PersistentDataType.STRING));
    }

    private static void verifyListRefresh(RustBeds plugin, World world, Player player, PlayerBedsData points,
            Inventory[] openInventory, ReadCounter owned, ReadCounter anchors) throws Exception {
        String bedId = UUID.randomUUID().toString();
        var bed = RegistrationQuotaProbe.placeBed(world, 440);
        world.getChunkAt(bed.getX() >> 4, -1);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), bedId);
        var savedBed = new BedData(BedData.RespawnPointType.BED, "Point 002", Material.RED_BED,
                "440:100:0", "440.5:100.5625:0.5", world.getName(), 0L, false);
        points.getPlayerBedData().entrySet().removeIf(row -> row.getValue().getBedName().equals("Point 002"));
        points.getPlayerBedData().put(bedId, savedBed);
        var store = plugin.getPlayerBedStore();
        require(store.savePlayerBeds(player.getUniqueId(), points), "saved the refresh budget page");

        var blockReads = new AtomicInteger();
        World observed = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[] {World.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("equals")) {
                        return args[0] == proxy || args[0] == world;
                    }
                    if (method.getName().equals("getBlockAt")) {
                        blockReads.incrementAndGet();
                    }
                    return invoke(world, method, args);
                });
        var serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Server server = Bukkit.getServer();
        var observedServer = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[] {Server.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getWorld") && world.getName().equals(args[0])) {
                        return observed;
                    }
                    if (method.getName().equals("getPlayer") && player.getUniqueId().equals(args[0])) {
                        return player;
                    }
                    return invoke(server, method, args);
                });
        var sessionField = RespawnMenuHandler.class.getDeclaredField("ACTIVE_SESSIONS");
        sessionField.setAccessible(true);
        var sessions = (java.util.Map<?, ?>) sessionField.get(null);
        var slotWrites = new AtomicInteger();
        var anchor = world.getBlockAt(408, 100, 8);
        var obstruction = anchor.getRelative(0, 1, 0);
        var charge = (RespawnAnchor) anchor.getBlockData();
        var config = plugin.getConfig();
        Object radius = config.get(HORIZONTAL);
        try (var beds = new ReadCounter(plugin.getBedBlockStore())) {
            serverField.set(null, observedServer);
            config.set(HORIZONTAL, 0);
            RespawnMenuHandler.openManageMenu(player, 0);
            Inventory inventory = openInventory[0];
            var holder = (RespawnMenuHolder) inventory.getHolder(false);
            var counted = (Inventory) Proxy.newProxyInstance(Inventory.class.getClassLoader(),
                    new Class<?>[] {Inventory.class}, (proxy, method, args) -> {
                        if (method.getName().equals("clear") || method.getName().equals("setItem")) {
                            slotWrites.addAndGet(args == null ? inventory.getSize() : 1);
                        }
                        return invoke(inventory, method, args);
                    });
            holder.setInventory(counted);
            openInventory[0] = counted;
            var session = sessions.get(player.getUniqueId());
            var refresh = RespawnMenuHandler.class.getDeclaredMethod("refreshOpenMenu", session.getClass());
            refresh.setAccessible(true);
            int bedSlot = -1;
            for (int slot = 0; slot < 45; slot++) {
                var item = inventory.getItem(slot);
                if (bedId.equals(item.getItemMeta().getPersistentDataContainer()
                        .get(PluginKeys.uuid(), PersistentDataType.STRING))) {
                    bedSlot = slot;
                    break;
                }
            }
            require(bedSlot >= 0, "cooldown fixture was visible on page one");
            for (int warmup = 0; warmup < 10; warmup++) {
                refresh.invoke(null, session);
            }
            for (String scenario : List.of("stable", "charge", "obstruction", "cooldown")) {
                long[] timings = new long[15];
                int sql = 0;
                int blocks = 0;
                int writes = 0;
                for (int sample = 0; sample < timings.length; sample++) {
                    boolean changed = sample % 2 == 0;
                    switch (scenario) {
                        case "charge" -> {
                            charge.setCharges(changed ? 2 : 3);
                            anchor.setBlockData(charge, false);
                        }
                        case "obstruction" -> obstruction.setType(changed ? Material.STONE : Material.AIR, false);
                        case "cooldown" -> {
                            savedBed.setBedCooldown(changed ? System.currentTimeMillis() + 30_000L : 0L);
                            require(store.savePlayerBeds(player.getUniqueId(), points), "saved changed cooldown");
                        }
                        default -> { }
                    }
                    owned.count = owned.strawUses = anchors.count = beds.count = 0;
                    blockReads.set(0);
                    slotWrites.set(0);
                    long start = System.nanoTime();
                    refresh.invoke(null, session);
                    timings[sample] = System.nanoTime() - start;
                    require(owned.count == 2 && owned.strawUses == 0 && anchors.count == 44 && beds.count == 1,
                            "each refresh read a current ownership snapshot, invite count and visible-point identities");
                    require(blockReads.get() >= 45 && !world.isChunkLoaded(1_000_008 >> 4, 0),
                            "each refresh inspected only loaded points on its page");
                    require(slotWrites.get() == (scenario.equals("stable") ? 0 : 1),
                            "each refresh wrote exactly the slots with changed contents");
                    sql += owned.count + anchors.count + beds.count;
                    blocks += blockReads.get();
                    writes += slotWrites.get();
                    switch (scenario) {
                        case "charge" -> require(inventory.getItem(0).getAmount() == (changed ? 2 : 3),
                                "anchor charge refreshed in place");
                        case "obstruction" -> require(inventory.getItem(0).getType() == Material.RESPAWN_ANCHOR
                                        && menuStatus(inventory.getItem(0)) == (changed ? BedStatus.OBSTRUCTED
                                                : BedStatus.AVAILABLE),
                                "obstruction refreshed in place");
                        case "cooldown" -> require(inventory.getItem(bedSlot).getType() == Material.RED_BED
                                        && menuStatus(inventory.getItem(bedSlot)) == (changed ? BedStatus.COOLDOWN
                                                : BedStatus.AVAILABLE),
                                "cooldown refreshed in place");
                        default -> { }
                    }
                }
                Arrays.sort(timings);
                plugin.getLogger().info("JAVA_LIST_REFRESH %s: %.1f SQL, %.1f block lookups, %.1f slot writes "
                                .formatted(scenario, (double) sql / timings.length, (double) blocks / timings.length,
                                        (double) writes / timings.length)
                        + "per 20 ticks; median %.2f ms, p95 %.2f ms".formatted(
                                timings[timings.length / 2] / 1_000_000.0, timings[timings.length - 1] / 1_000_000.0));
                charge.setCharges(3);
                anchor.setBlockData(charge, false);
                obstruction.setType(Material.AIR, false);
                refresh.invoke(null, session);
            }

            measureStrawPages(plugin, world, player, points, counted, session, refresh, owned, anchors, beds,
                    blockReads, slotWrites, serverField, server, observedServer);

            // The last-page refresh check uses a loaded row so it can run within one server tick.
            String lastId = points.getPlayerBedData().entrySet().stream()
                    .filter(row -> row.getValue().getBedName().equals("Point 090")).findFirst().orElseThrow().getKey();
            points.getPlayerBedData().put(lastId, anchorData(world, "Point 090", 408, false));
            require(store.savePlayerBeds(player.getUniqueId(), points), "saved the last-page refresh fixture");
            RespawnMenuHandler.openManageMenu(player, 2);
            Inventory lastPage = openInventory[0];
            require(((RespawnMenuHolder) lastPage.getHolder(false)).getPage() == 2, "opened the last page");
            points.getPlayerBedData().remove(lastId);
            require(store.savePlayerBeds(player.getUniqueId(), points), "removed the last row on page three");
            refresh.invoke(null, session);
            require(openInventory[0] != lastPage
                            && ((RespawnMenuHolder) openInventory[0].getHolder(false)).getPage() == 1,
                    "refresh reopened the last valid page after the current page disappeared");
        } finally {
            serverField.set(null, server);
            config.set(HORIZONTAL, radius);
            var cancel = RespawnMenuHandler.class.getDeclaredMethod("cancelSession", UUID.class);
            cancel.setAccessible(true);
            cancel.invoke(null, player.getUniqueId());
            require(store.savePlayerBeds(player.getUniqueId(), null), "removed refresh budget ownership");
        }
    }

    private static void measureStrawPages(RustBeds plugin, World world, Player player, PlayerBedsData ordinary,
            Inventory inventory, Object session, java.lang.reflect.Method refresh, ReadCounter owned,
            ReadCounter anchors, ReadCounter beds, AtomicInteger blocks, AtomicInteger writes,
            Field serverField, Server server, Server observedServer) throws Exception {
        var config = plugin.getConfig();
        var store = plugin.getPlayerBedStore();
        var previous = config.getConfigurationSection("straw-beds").getValues(false);
        var straw = new PlayerBedsData();
        try {
            serverField.set(null, server);
            config.set("straw-beds.enabled", true);
            config.set("straw-beds.max-beds", 6);
            config.set("straw-beds.respawn-use-limit", 5);
            for (int index = 0; index < 6; index++) {
                int x = 450 + 3 * index;
                var head = RegistrationQuotaProbe.placeBed(world, x, Material.STRAW_BED);
                world.getBlockAt(x + 1, 99, 0).setType(Material.STONE, false);
                world.getChunkAt(x >> 4, -1);
                PlayerUtils.registerRespawnPoint(player, head, BedData.RespawnPointType.STRAW_BED);
                String uuid = BedsUtils.getRespawnPointUuid(head);
                require(uuid != null, "registered a Straw Bed for the page measurement");
                var point = store.readOwnedPoint(player.getUniqueId(), uuid);
                point.setBedName("A Straw %02d".formatted(index));
                straw.getPlayerBedData().put(uuid, point);
            }
            serverField.set(null, observedServer);
            var mixed = new PlayerBedsData();
            mixed.getPlayerBedData().putAll(ordinary.getPlayerBedData());
            mixed.getPlayerBedData().putAll(straw.getPlayerBedData());
            for (var page : List.of(straw, mixed)) {
                String label = page == straw ? "straw-only" : "mixed";
                require(store.savePlayerBeds(player.getUniqueId(), page), "saved the " + label + " measurement");
                for (int warmup = 0; warmup < 10; warmup++) {
                    refresh.invoke(null, session);
                }
                long[] timing = new long[15];
                int totalSql = 0;
                int totalBlocks = 0;
                int totalUses = 0;
                for (int sample = 0; sample < timing.length; sample++) {
                    owned.count = owned.strawUses = anchors.count = beds.count = 0;
                    blocks.set(0);
                    writes.set(0);
                    long start = System.nanoTime();
                    refresh.invoke(null, session);
                    timing[sample] = System.nanoTime() - start;
                    require(writes.get() == 0, "unchanged Straw Bed pages wrote no slots");
                    require(owned.strawUses == straw.getPlayerBedData().size(),
                            "only the six visible Straw Bed rows each read one balance");
                    totalSql += owned.count + anchors.count + beds.count;
                    totalBlocks += blocks.get();
                    totalUses += owned.strawUses;
                }
                var visibleStraw = new HashSet<String>();
                for (ItemStack item : inventory.getContents()) {
                    if (item != null && item.getType() == Material.STRAW_BED) {
                        var meta = item.getItemMeta();
                        visibleStraw.add(meta.getPersistentDataContainer().get(PluginKeys.uuid(), PersistentDataType.STRING));
                        require(meta.lore().stream().map(PlainTextComponentSerializer.plainText()::serialize)
                                        .anyMatch("Respawn uses: 5"::equals),
                                "each measured Straw Bed row displayed its balance");
                    }
                }
                require(visibleStraw.equals(straw.getPlayerBedData().keySet()), "both measured pages showed all six mats");
                Arrays.sort(timing);
                plugin.getLogger().info("STRAW_LIST_REFRESH %s: %.1f SQL (%.1f wear reads), %.1f block lookups, "
                        .formatted(label, totalSql / 15.0, totalUses / 15.0, totalBlocks / 15.0)
                        + "0 slot writes, median %.2f ms".formatted(timing[7] / 1_000_000.0));
            }
        } finally {
            config.createSection("straw-beds", previous);
            require(store.savePlayerBeds(player.getUniqueId(), ordinary), "restored ordinary page fixture");
        }
    }

    private static void verifyKnownPlayerReads(RustBeds plugin, World world) throws Exception {
        var serverField = JavaPlugin.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Server server = plugin.getServer();
        var offline = new ArrayList<OfflinePlayer>();
        var online = new ArrayList<Player>();
        var nameReads = new AtomicInteger();
        var scans = new AtomicInteger();
        UUID owner = new UUID(0L, 200);
        UUID existingOwner = new UUID(0L, 201);
        String pointId = UUID.randomUUID().toString();
        var points = new PlayerBedsData();
        points.getPlayerBedData().put(pointId, anchorData(world, "Share candidate budget", 408, true));
        var store = plugin.getPlayerBedStore();
        require(store.savePlayerBeds(existingOwner, points), "saved the excluded existing owner");
        for (int i = 0; i < 120; i++) {
            UUID id = new UUID(0L, 200 + i);
            // Exercise the case-insensitive name tie, its UUID tiebreaker, and online-first order.
            String name = i == 2 ? "alpha" : i == 3 ? "ALPHA" : "Target %03d".formatted(119 - i);
            Player candidate = rosterPlayer(id, name, i % 10 == 0, nameReads);
            offline.add(candidate);
            if (candidate.isOnline()) {
                online.add(candidate);
            }
        }
        offline.add(null);
        var observed = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(), new Class<?>[] {Server.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getOnlinePlayers" -> online;
                    case "getOfflinePlayers" -> {
                        scans.incrementAndGet();
                        yield offline.toArray(OfflinePlayer[]::new);
                    }
                    default -> invoke(server, method, args);
                });
        serverField.set(plugin, observed);
        UUID joined = new UUID(0L, 400);
        try (var reads = new ReadCounter(store)) {
            List<OfflinePlayer> expected = offline.stream()
                    .filter(player -> player != null && !Set.of(owner, existingOwner).contains(player.getUniqueId()))
                    .sorted(PlayerUtils.offlinePlayerListComparator()).toList();
            int oldNameReads = nameReads.getAndSet(0);
            var targets = PlayerUtils.getKnownPlayerTargets(owner, pointId);
            require(targets.equals(expected) && targets.size() == 118
                            && new HashSet<>(targets.stream().map(OfflinePlayer::getUniqueId).toList()).size() == 118,
                    "known targets preserved ordering and offline eligibility, and deduplicated the online overlap");
            require(reads.count == 1 && scans.get() == 1 && nameReads.get() == 118,
                    "target view read one ownership exclusion, scanned once, and resolved each candidate name once");
            require(targets.indexOf(offline.get(2)) + 1 == targets.indexOf(offline.get(3)),
                    "case-insensitive name ties are ordered by UUID");
            plugin.getLogger().info("KNOWN_PLAYER_TARGET_BUDGET=120 known players, 118 candidates, 1 roster scan, "
                    + "1 owner query, name projections " + oldNameReads + " -> " + nameReads.get());

            require(store.savePlayerBeds(joined, points), "saved a newly acquired point before the next view");
            require(store.savePlayerBeds(existingOwner, null), "removed previous ownership before the next view");
            Player newcomer = rosterPlayer(joined, "A newcomer", true, nameReads);
            online.add(newcomer);
            offline.add(rosterPlayer(new UUID(0L, 401), "A returning player", false, nameReads));
            var refreshed = PlayerUtils.getKnownPlayerTargets(owner, pointId);
            require(scans.get() == 2 && refreshed.stream().noneMatch(player -> player == newcomer)
                            && refreshed.stream().anyMatch(player -> player.getUniqueId().equals(existingOwner))
                            && refreshed.stream().anyMatch(player -> player.getName().equals("A returning player")),
                    "the next view refreshed both the roster and existing ownership exclusions");
        } finally {
            serverField.set(plugin, server);
            require(store.savePlayerBeds(existingOwner, null) && store.savePlayerBeds(joined, null),
                    "removed target-budget fixture ownership");
        }
    }

    private static Player rosterPlayer(UUID id, String name, boolean online, AtomicInteger nameReads) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> {
                        nameReads.incrementAndGet();
                        yield name;
                    }
                    case "isOnline", "isConnected" -> online;
                    case "hasPlayedBefore" -> true;
                    case "getPlayer" -> null;
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.toString());
                });
    }

    static BedData anchorData(World world, String name, int x, boolean primary) {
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

    static final class ReadCounter implements AutoCloseable {
        private final Object store;
        private final Field field;
        final Connection connection;
        int count;
        int selectedReads;
        int strawUses;
        int writes;
        private int writtenRows;

        ReadCounter(Object store) throws ReflectiveOperationException {
            this.store = store;
            field = store.getClass().getDeclaredField("connection");
            field.setAccessible(true);
            connection = (Connection) field.get(store);
            var counting = Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                    (proxy, method, args) -> {
                        Object result = invoke(connection, method, args);
                        if (method.getName().equals("prepareStatement") && args[0] instanceof String sql) {
                            String query = sql.stripLeading();
                            if (query.startsWith("SELECT")) {
                                count++;
                                if (query.startsWith("SELECT sleep_uses, respawn_uses, joint_uses")) {
                                    strawUses++;
                                }
                                if (query.contains("AND bed_uuid = ? COLLATE NOCASE")) {
                                    selectedReads++;
                                }
                            } else if (query.startsWith("UPDATE player_beds") || query.startsWith("INSERT INTO player_beds")
                                    || query.startsWith("DELETE FROM player_beds")) {
                                return countWrites((PreparedStatement) result);
                            }
                        }
                        return result;
                    });
            field.set(store, counting);
        }

        private PreparedStatement countWrites(PreparedStatement statement) {
            return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                    new Class<?>[] {PreparedStatement.class}, (proxy, method, args) -> {
                        Object result = invoke(statement, method, args);
                        switch (method.getName()) {
                            case "executeUpdate" -> {
                                writes++;
                                writtenRows += (int) result;
                            }
                            case "executeBatch" -> {
                                for (int affected : (int[]) result) {
                                    writes++;
                                    writtenRows += affected;
                                }
                            }
                            default -> { }
                        }
                        return result;
                    });
        }

        @Override
        public void close() throws IllegalAccessException {
            field.set(store, connection);
        }
    }
}
