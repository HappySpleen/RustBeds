package me.happy.rustbeds;

import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import me.happy.rustbeds.gui.AdminBedsMenuHolder;
import me.happy.rustbeds.gui.AdminBedsMenuHolder.ViewType;
import me.happy.rustbeds.listeners.AdminBedsMenuHandler;
import me.happy.rustbeds.listeners.BedMenuInputListener;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.PluginKeys;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.geysermc.cumulus.form.CustomForm;
import org.geysermc.cumulus.form.Form;
import org.geysermc.cumulus.form.SimpleForm;
import testsupport.floodgate.FormProbeProvider;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class AdminPermissionChecks {
    private final JavaPlugin probe;
    private final RustBeds plugin;
    private final AdminBedsMenuHandler adminListener;
    private final BedMenuInputListener renameListener;
    private final FormProbeProvider formProvider;
    private final UUID owner = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();
    private final String pointId = UUID.randomUUID().toString();
    private final TestPlayer javaAdmin = new TestPlayer();
    private final TestPlayer bedrockAdmin = new TestPlayer();
    private Form staleForm;

    private AdminPermissionChecks(JavaPlugin probe, RustBeds plugin, World world) {
        this.probe = probe;
        this.plugin = plugin;
        adminListener = new AdminBedsMenuHandler(plugin);
        renameListener = new BedMenuInputListener(plugin);
        formProvider = (FormProbeProvider) Bukkit.getPluginManager().getPlugin("floodgate");
        formProvider.connect(bedrockAdmin.id);
        var bed = RegistrationQuotaProbe.placeBed(world, 36);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), pointId);
        var points = new PlayerBedsData();
        points.getPlayerBedData().put(pointId, new BedData(BedData.RespawnPointType.BED, "Original",
                Material.RED_BED, "36:100:0", "36:101:0", world.getName(), 0L, true));
        require(plugin.getPlayerBedStore().savePlayerBeds(owner, points), "admin permission fixture saved");
        plugin.getConfig().set("exclusive-bed", false);
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        var checks = new AdminPermissionChecks(probe, plugin, world);
        var steps = new ArrayDeque<Step>(List.of(
                checks::javaMenus,
                checks::javaRenameRevokedAfterClick,
                checks::javaRenameRevokedAtCommit,
                checks::javaRenameAuthorized,
                checks::javaRenameCloseRevoked,
                checks::bedrockOpenNested,
                checks::bedrockRevokeNested,
                checks::bedrockRevokeTarget,
                checks::bedrockRevokeDetails,
                checks::bedrockRenameOpen,
                checks::bedrockRenameRevoke,
                checks::bedrockRenameReopen,
                checks::bedrockRenameSubmit,
                checks::bedrockRenameCommitted));
        checks.runStep(steps, finish);
    }

    private void runStep(ArrayDeque<Step> steps, Consumer<Throwable> finish) {
        try {
            Step next = steps.pollFirst();
            if (next == null) {
                finish.accept(null);
                return;
            }
            next.run();
            Bukkit.getScheduler().runTaskLater(probe, () -> runStep(steps, finish), 3L);
        } catch (Exception | AssertionError failure) {
            finish.accept(failure);
        }
    }

    private void javaMenus() throws Exception {
        javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
        AdminBedsMenuHandler.openOwnerMenu(javaAdmin.player, 0);
        require(javaAdmin.holder().getViewType() == ViewType.OWNER_LIST, "current alias opens the Java admin menu");
        openActions(javaAdmin);
        adminClick(javaAdmin, 14);
        require(javaAdmin.holder().getViewType() == ViewType.TELEPORT_TARGET_LIST, "Java nested teleport opens");
        InventoryView teleport = javaAdmin.view;
        javaAdmin.permission = null;
        adminClick(javaAdmin, 49);
        require(!javaAdmin.holder().isValid() && javaAdmin.denied(), "revoked nested teleport view invalidated");
        javaAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        adminClick(javaAdmin, 49);
        require(javaAdmin.view == teleport, "permission restoration cannot replay the invalidated view");

        openActions(javaAdmin);
        adminClick(javaAdmin, 15);
        require(javaAdmin.holder().getViewType() == ViewType.GRANT_TARGET_LIST, "legacy alias opens nested grant");
        javaAdmin.view.getTopInventory().setItem(0, recipientItem());
        javaAdmin.permission = null;
        adminClick(javaAdmin, 0);
        require(!javaAdmin.holder().isValid() && javaAdmin.denied(), "Java nested grant rejects revocation");
        require(plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null, "Java denied grant wrote no owner");

        javaAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        openActions(javaAdmin);
        adminClick(javaAdmin, 12);
        require(javaAdmin.teleports == 1, "authorized admin action executes using the legacy alias");
    }

    private void javaRenameRevokedAfterClick() throws Exception {
        javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
        setAnvil(javaAdmin, "Denied Java name");
        renameClick(javaAdmin);
        javaAdmin.permission = null;
    }

    private void javaRenameRevokedAtCommit() throws Exception {
        requireName("Original");
        require(!prompts().containsKey(javaAdmin.id) && javaAdmin.denied(), "queued Java rename token invalidated");
        javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
        setAnvil(javaAdmin, "Denied during close");
        javaAdmin.onClose = () -> javaAdmin.permission = null;
        renameClick(javaAdmin);
    }

    private void javaRenameAuthorized() throws Exception {
        requireName("Original");
        require(javaAdmin.denied(), "Java rename rechecks permission after the anvil closes");
        javaAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        setAnvil(javaAdmin, "Authorized Java name");
        renameClick(javaAdmin);
    }

    private void javaRenameCloseRevoked() throws Exception {
        requireName("Authorized Java name");
        setAnvil(javaAdmin, "Cancelled Java name");
        renameListener.onAnvilClose(new InventoryCloseEvent(javaAdmin.view));
        javaAdmin.close();
        javaAdmin.permission = null;
    }

    private void bedrockOpenNested() throws Exception {
        require(javaAdmin.holder() == null && javaAdmin.denied(), "scheduled Java close does not reopen a revoked view");
        bedrockAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        openActions(bedrockAdmin);
        choose(bedrockAdmin, "Give point");
    }

    private void bedrockRevokeNested() throws Exception {
        require(formProvider.currentForm(bedrockAdmin.id).title().equals("Give respawn point"),
                "Bedrock opened the nested grant view with the legacy alias");
        choose(bedrockAdmin, "Back");
        bedrockAdmin.permission = null;
    }

    private void bedrockRevokeTarget() throws Exception {
        requireNoBedrockView();
        bedrockAdmin.permission = RustBeds.ADMIN_PERMISSION;
        // Supply a recipient without logging in a separate Minecraft client.
        var holder = new AdminBedsMenuHolder(bedrockAdmin.id, ViewType.GRANT_TARGET_LIST, 0, 0, owner, pointId);
        Inventory inventory = Bukkit.createInventory(holder, 54);
        holder.setInventory(inventory);
        inventory.setItem(0, recipientItem());
        var present = AdminBedsMenuHandler.class.getDeclaredMethod("presentMenu", Player.class,
                AdminBedsMenuHolder.class, String.class, int.class);
        present.setAccessible(true);
        present.invoke(null, bedrockAdmin.player, holder, "Give respawn point", 47);
        staleForm = formProvider.currentForm(bedrockAdmin.id);
        choose(bedrockAdmin, "Probe recipient");
        bedrockAdmin.permission = null;
    }

    private void bedrockRevokeDetails() throws Exception {
        requireNoBedrockView();
        require(plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null,
                "Bedrock denied nested grant added no owner");
        bedrockAdmin.permission = RustBeds.ADMIN_PERMISSION;
        formProvider.respond(bedrockAdmin.id, staleForm, "0");
        AdminBedsMenuHandler.openOwnerBedsMenu(bedrockAdmin.player, owner, 0);
        choose(bedrockAdmin, "Respawn point details");
        bedrockAdmin.permission = null;
    }

    private void bedrockRenameOpen() throws Exception {
        requireNoBedrockView();
        require(plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null, "old Bedrock response is inert");
        bedrockAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        openActions(bedrockAdmin);
        choose(bedrockAdmin, "Rename point");
    }

    private void bedrockRenameRevoke() throws Exception {
        staleForm = formProvider.currentForm(bedrockAdmin.id);
        require(staleForm instanceof CustomForm, "authorized Bedrock rename opens a native form");
        formProvider.respond(bedrockAdmin.id, staleForm, "[\"Denied Bedrock name\"]");
        bedrockAdmin.permission = null;
    }

    private void bedrockRenameReopen() throws Exception {
        requireNoBedrockView();
        requireName("Authorized Java name");
        require(!prompts().containsKey(bedrockAdmin.id), "revoked Bedrock rename token invalidated");
        bedrockAdmin.permission = RustBeds.ADMIN_PERMISSION;
        formProvider.respond(bedrockAdmin.id, staleForm, "[\"Stale Bedrock name\"]");
        openActions(bedrockAdmin);
        choose(bedrockAdmin, "Rename point");
    }

    private void bedrockRenameSubmit() throws Exception {
        requireName("Authorized Java name");
        Form rename = formProvider.currentForm(bedrockAdmin.id);
        require(rename instanceof CustomForm, "fresh Bedrock rename uses a new token");
        formProvider.respond(bedrockAdmin.id, rename, "[\"Authorized Bedrock name\"]");
    }

    private void bedrockRenameCommitted() throws Exception {
        requireName("Authorized Bedrock name");
        require(!prompts().containsKey(bedrockAdmin.id), "successful Bedrock rename consumed the token");
    }

    private void openActions(TestPlayer admin) {
        AdminBedsMenuHandler.openActionMenu(admin.player, owner, 0, pointId);
    }

    private void requireNoBedrockView() {
        require(formProvider.currentForm(bedrockAdmin.id) == null && bedrockAdmin.denied(),
                "revoked Bedrock response closed the current path");
    }

    private void requireName(String name) throws Exception {
        require(name.equals(plugin.getPlayerBedStore().readOwnedPoint(owner, pointId).getBedName()),
                "saved point name is " + name);
    }

    private void choose(TestPlayer admin, String text) throws Exception {
        Form form = formProvider.currentForm(admin.id);
        require(form instanceof SimpleForm, "expected a Bedrock choice form for " + text);
        var buttons = ((SimpleForm) form).buttons();
        for (int index = 0; index < buttons.size(); index++) {
            if (ChatColor.stripColor(buttons.get(index).text()).startsWith(text)) {
                formProvider.respond(admin.id, form, Integer.toString(index));
                return;
            }
        }
        throw new AssertionError("Missing Bedrock choice " + text);
    }

    private ItemStack recipientItem() {
        ItemStack item = ItemStack.of(Material.PLAYER_HEAD);
        item.editMeta(meta -> {
            meta.displayName(net.kyori.adventure.text.Component.text("Probe recipient"));
            meta.getPersistentDataContainer().set(PluginKeys.adminTarget(), PersistentDataType.STRING,
                    recipient.toString());
        });
        return item;
    }

    private void adminClick(TestPlayer admin, int slot) {
        InventoryClickEvent event = click(admin.view, slot, InventoryType.SlotType.CONTAINER);
        adminListener.onMenuClick(event);
        require(event.isCancelled(), "Java admin click is cancelled");
    }

    private void renameClick(TestPlayer admin) {
        InventoryClickEvent event = click(admin.view, 2, InventoryType.SlotType.RESULT);
        renameListener.onAnvilClick(event);
        require(event.isCancelled(), "Java rename click is cancelled");
    }

    private static InventoryClickEvent click(InventoryView view, int slot, InventoryType.SlotType type) {
        return new InventoryClickEvent(view, type, slot, ClickType.LEFT, InventoryAction.PICKUP_ALL);
    }

    private void setAnvil(TestPlayer admin, String input) throws Exception {
        Inventory storage = Bukkit.createInventory(null, InventoryType.ANVIL);
        AnvilInventory anvil = (AnvilInventory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {AnvilInventory.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getSize" -> storage.getSize();
                    case "getItem" -> storage.getItem((int) args[0]);
                    case "setItem" -> {
                        storage.setItem((int) args[0], (ItemStack) args[1]);
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
        AnvilView view = (AnvilView) admin.view(anvil, input);
        admin.view = view;
        Class<?> type = Class.forName(BedMenuInputListener.class.getName() + "$RenamePrompt",
                true, BedMenuInputListener.class.getClassLoader());
        var constructor = type.getDeclaredConstructor(UUID.class, String.class, int.class, String.class, AnvilView.class);
        constructor.setAccessible(true);
        prompts().put(admin.id, constructor.newInstance(owner, pointId, 0, input, view));
    }

    @SuppressWarnings("unchecked")
    private static Map<UUID, Object> prompts() throws Exception {
        var field = BedMenuInputListener.class.getDeclaredField("RENAME_PROMPTS");
        field.setAccessible(true);
        return (Map<UUID, Object>) field.get(null);
    }

    @FunctionalInterface
    private interface Step {
        void run() throws Exception;
    }

    private static final class TestPlayer {
        private final UUID id = UUID.randomUUID();
        private final List<String> messages = new ArrayList<>();
        private InventoryView view;
        private String permission;
        private Runnable onClose;
        private int teleports;
        private final PlayerInventory inventory = (PlayerInventory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {PlayerInventory.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getSize")) {
                        return 0;
                    }
                    throw new UnsupportedOperationException(method.toString());
                });
        private final Player player = (Player) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {Player.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "AdminProbe";
                    case "getPlayer" -> proxy;
                    case "isOnline" -> true;
                    case "hasPermission" -> args[0].equals(permission);
                    case "getInventory" -> inventory;
                    case "getOpenInventory" -> view;
                    case "openInventory" -> view = view((Inventory) args[0], null);
                    case "closeInventory" -> { close(); yield null; }
                    case "teleport" -> { teleports++; yield true; }
                    case "sendMessage" -> { messages.add(ChatColor.stripColor(String.valueOf(args[0]))); yield null; }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
        TestPlayer() {
            close();
        }

        InventoryView view(Inventory top, String renameText) {
            Class<?> type = renameText == null ? InventoryView.class : AnvilView.class;
            return (InventoryView) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {type},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getPlayer" -> player;
                        case "getTopInventory" -> top;
                        case "getInventory" -> top;
                        case "getItem" -> top.getItem((int) args[0]);
                        case "convertSlot" -> args[0];
                        case "getRenameText" -> renameText;
                        default -> throw new UnsupportedOperationException(method.toString());
                    });
        }

        void close() {
            view = view(Bukkit.createInventory(null, 9), null);
            if (onClose != null) {
                Runnable callback = onClose;
                onClose = null;
                callback.run();
            }
        }

        AdminBedsMenuHolder holder() {
            return view.getTopInventory().getHolder() instanceof AdminBedsMenuHolder holder ? holder : null;
        }

        boolean denied() {
            return !messages.isEmpty() && messages.getLast().contains("do not have permission");
        }
    }
}
