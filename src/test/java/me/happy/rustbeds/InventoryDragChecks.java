package me.happy.rustbeds;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import me.happy.rustbeds.gui.AdminBedsMenuHolder;
import me.happy.rustbeds.gui.RespawnMenuHolder;
import me.happy.rustbeds.listeners.BedMenuInputListener;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MenuType;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.java.JavaPlugin;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

/** Drives Paper's actual inventory click, drag, and close implementations without a network client. */
final class InventoryDragChecks implements Listener {
    private static final Material ITEM = Material.DIAMOND;
    private static final int AMOUNT = 12;
    private final Player player;
    private final PaperMenu menu;
    private InventoryDragEvent lastDrag;

    private InventoryDragChecks(PaperMenu menu) {
        this.menu = menu;
        player = menu.player;
    }

    static void run(JavaPlugin probe) throws Exception {
        try (PaperMenu menu = new PaperMenu(Bukkit.getWorlds().getFirst())) {
            var checks = new InventoryDragChecks(menu);
            Bukkit.getPluginManager().registerEvents(checks, probe);
            try {
                checks.checkRespawnView();
                checks.checkAdminView();
                checks.checkExactRenameAnvil();
                checks.checkUnrelatedChest();
            } finally {
                HandlerList.unregisterAll(checks);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void observeDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() == player) {
            lastDrag = event;
        }
    }

    private void checkRespawnView() throws Exception {
        var holder = new RespawnMenuHolder(player.getUniqueId(), RespawnMenuHolder.ViewType.MANAGE_LIST, 0, null);
        Inventory top = Bukkit.createInventory(holder, 54);
        holder.setInventory(top);
        player.openInventory(top);
        checkGuardedDrag(0);
    }

    private void checkAdminView() throws Exception {
        var holder = new AdminBedsMenuHolder(player.getUniqueId(), AdminBedsMenuHolder.ViewType.GRANT_TARGET_LIST,
                0, 0, UUID.randomUUID(), UUID.randomUUID().toString());
        Inventory top = Bukkit.createInventory(holder, 54);
        holder.setInventory(top);
        player.openInventory(top);
        checkGuardedDrag(0);
    }

    private void checkExactRenameAnvil() throws Exception {
        BedMenuInputListener.beginRenamePrompt(player, UUID.randomUUID().toString(), 0, "Drag probe");
        Map<UUID, Object> prompts = renamePrompts();
        Object stalePrompt = prompts.get(player.getUniqueId());
        require(stalePrompt != null, "RustBeds opened a tracked rename anvil");
        checkGuardedDrag(1);
        require(!prompts.containsKey(player.getUniqueId()), "closing a rename anvil consumed its prompt");

        player.openInventory(MenuType.ANVIL.builder().checkReachable(false).build(player));
        // A prompt for the previous view must not make this anvil a RustBeds view.
        prompts.put(player.getUniqueId(), stalePrompt);
        try {
            checkUnrelatedDrag();
        } finally {
            prompts.remove(player.getUniqueId());
        }
    }

    private void checkUnrelatedChest() throws Exception {
        player.openInventory(Bukkit.createInventory(null, 27));
        checkUnrelatedDrag();
    }

    private void checkGuardedDrag(int topSlot) throws Exception {
        InventoryView view = player.getOpenInventory();
        int bottomSlot = view.getTopInventory().getSize() + 1;
        int initialCount = pickUpStack(view);

        // Paper routes a one-slot quick craft through its click path.
        if (!(view instanceof AnvilView)) {
            drag(topSlot, topSlot + 1);
            require(lastDrag.isCancelled(), "top-only drag is cancelled");
            require(empty(view.getItem(topSlot)) && empty(view.getItem(topSlot + 1)),
                    "top-only drag left both upper slots empty");
            require(count(view.getCursor(), ITEM) == AMOUNT, "top-only drag restored the cursor");
        }

        drag(topSlot, bottomSlot);
        require(lastDrag.isCancelled(), "mixed top/bottom drag is cancelled in full");
        require(empty(view.getItem(topSlot)) && empty(view.getItem(bottomSlot)), "mixed drag changed neither inventory");
        require(count(view.getCursor(), ITEM) == AMOUNT, "mixed drag restored the entire cursor stack");

        drag(bottomSlot, bottomSlot + 1);
        require(!lastDrag.isCancelled(), "bottom-only drag works in a RustBeds view");
        require(count(view.getItem(bottomSlot), ITEM) == 1 && count(view.getItem(bottomSlot + 1), ITEM) == 1
                && count(view.getCursor(), ITEM) == AMOUNT - 2, "bottom-only drag places one item in each slot");
        player.closeInventory();
        require(countItems(ITEM) == initialCount && countItems(Material.GOLD_INGOT) == 5,
                "closing the RustBeds view preserved the player's item counts");
        require(empty(player.getItemOnCursor()), "close returned carried items to the player inventory");
    }

    private void checkUnrelatedDrag() throws Exception {
        InventoryView view = player.getOpenInventory();
        int bottomSlot = view.getTopInventory().getSize() + 1;
        pickUpStack(view);
        drag(0, bottomSlot);
        require(!lastDrag.isCancelled(), "mixed drag works in an unrelated inventory");
        require(count(view.getItem(0), ITEM) == 1 && count(view.getItem(bottomSlot), ITEM) == 1,
                "unrelated mixed drag placed items in both inventories");
        require(count(view.getCursor(), ITEM) == AMOUNT - 2, "unrelated drag deducted the placed items");
        player.closeInventory();
    }

    private int pickUpStack(InventoryView view) throws Exception {
        player.getInventory().clear();
        player.getInventory().setItem(0, ItemStack.of(Material.GOLD_INGOT, 5));
        int slot = view.getTopInventory().getSize() + 3;
        view.setItem(slot, ItemStack.of(ITEM, AMOUNT));
        int initialCount = countItems(ITEM);
        menu.click(slot, 0, "PICKUP");
        require(initialCount == AMOUNT && count(view.getCursor(), ITEM) == AMOUNT,
                "Paper picked the initial stack up from the player inventory");
        return initialCount;
    }

    private void drag(Integer... slots) throws Exception {
        lastDrag = null;
        menu.click(InventoryView.OUTSIDE, menu.dragMask(0), "QUICK_CRAFT");
        for (int slot : slots) {
            menu.click(slot, menu.dragMask(1), "QUICK_CRAFT");
        }
        menu.click(InventoryView.OUTSIDE, menu.dragMask(2), "QUICK_CRAFT");
        require(lastDrag != null && lastDrag.getRawSlots().equals(Set.of(slots)),
                "Paper drag for " + Arrays.toString(slots) + " fired with "
                        + (lastDrag == null ? "no event" : lastDrag.getRawSlots()));
    }

    private int countItems(Material material) {
        return Arrays.stream(player.getInventory().getContents()).mapToInt(item -> count(item, material)).sum();
    }

    private static int count(ItemStack item, Material material) {
        return item != null && item.getType() == material ? item.getAmount() : 0;
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, Object> renamePrompts() throws Exception {
        Field field = BedMenuInputListener.class.getDeclaredField("RENAME_PROMPTS");
        field.setAccessible(true);
        return (Map<UUID, Object>) field.get(null);
    }

    // The probe compiles against the Paper API; only this fixture uses the pinned test server's internals.
    static final class PaperMenu implements AutoCloseable {
        private final Object serverPlayer;
        private final Object channel;
        private final Class<?> inputType;
        private final Field activeMenu;
        private final Method click;
        private final Method dragMask;
        final Player player;

        PaperMenu(World world) throws Exception {
            this(world, UUID.randomUUID());
        }

        PaperMenu(World world, UUID id) throws Exception {
            Class<?> serverType = Class.forName("net.minecraft.server.MinecraftServer");
            Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
            Class<?> levelType = Class.forName("net.minecraft.server.level.ServerLevel");
            Object level = world.getClass().getMethod("getHandle").invoke(world);
            Class<?> profileType = Class.forName("com.mojang.authlib.GameProfile");
            Object profile = profileType.getConstructor(UUID.class, String.class)
                    .newInstance(id, "RustBedsDrag");
            Class<?> clientInfoType = Class.forName("net.minecraft.server.level.ClientInformation");
            Object clientInfo = clientInfoType.getMethod("createDefault").invoke(null);
            Class<?> serverPlayerType = Class.forName("net.minecraft.server.level.ServerPlayer");
            serverPlayer = serverPlayerType.getConstructor(serverType, levelType, profileType, clientInfoType)
                    .newInstance(server, level, profile, clientInfo);

            Class<?> packetFlowType = Class.forName("net.minecraft.network.protocol.PacketFlow");
            Object packetFlow = packetFlowType.getField("SERVERBOUND").get(null);
            Class<?> connectionType = Class.forName("net.minecraft.network.Connection");
            Object connection = connectionType.getConstructor(packetFlowType).newInstance(packetFlow);
            channel = Class.forName("io.netty.channel.embedded.EmbeddedChannel").getConstructor().newInstance();
            connectionType.getField("channel").set(connection, channel);
            Class<?> cookieType = Class.forName("net.minecraft.server.network.CommonListenerCookie");
            Object cookie = cookieType.getMethod("createInitial", profileType, boolean.class).invoke(null, profile, false);
            Class<?> listenerType = Class.forName("net.minecraft.server.network.ServerGamePacketListenerImpl");
            Object listener = listenerType.getConstructor(serverType, connectionType, serverPlayerType, cookieType)
                    .newInstance(server, connection, serverPlayer, cookie);
            serverPlayerType.getField("connection").set(serverPlayer, listener);
            serverPlayerType.getMethod("initInventoryMenu").invoke(serverPlayer);

            player = (Player) serverPlayerType.getMethod("getBukkitEntity").invoke(serverPlayer);
            activeMenu = serverPlayerType.getField("containerMenu");
            inputType = Class.forName("net.minecraft.world.inventory.ContainerInput");
            Class<?> menuType = Class.forName("net.minecraft.world.inventory.AbstractContainerMenu");
            click = menuType.getMethod("clicked", int.class, int.class, inputType,
                    Class.forName("net.minecraft.world.entity.player.Player"));
            dragMask = menuType.getMethod("getQuickcraftMask", int.class, int.class);
        }

        void click(int slot, int button, String input) throws Exception {
            click.invoke(activeMenu.get(serverPlayer), slot, button, inputType.getField(input).get(null), serverPlayer);
        }

        int dragMask(int stage) throws Exception {
            return (int) dragMask.invoke(null, stage, 1);
        }

        void disconnect() throws ReflectiveOperationException {
            serverPlayer.getClass().getMethod("disconnect").invoke(serverPlayer);
        }

        @Override
        public void close() throws Exception {
            channel.getClass().getMethod("finishAndReleaseAll").invoke(channel);
        }
    }
}
