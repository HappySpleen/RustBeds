package me.happy.rustbeds;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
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
import me.happy.rustbeds.utils.PlayerUtils;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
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
import org.geysermc.cumulus.form.impl.FormDefinitions;
import testsupport.floodgate.FormProbeProvider;
import testsupport.floodgate.FormProbeProvider.SendFailure;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class AdminPermissionChecks {
    private static final int COLD_STAFF_X = 8197;
    private final JavaPlugin probe;
    private final RustBeds plugin;
    private final World world;
    private final String coldPointId = UUID.randomUUID().toString();
    private final AdminBedsMenuHandler adminListener;
    private final BedMenuInputListener renameListener;
    private final FormProbeProvider formProvider;
    private final UUID owner = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();
    private final String pointId = UUID.randomUUID().toString();
    private final TestPlayer javaAdmin = new TestPlayer();
    private final TestPlayer bedrockAdmin = new TestPlayer();
    private AdminBedsMenuHolder revokedMenu;
    private InventoryView reopenedView;
    private Form staleForm;
    private Form recoveredAdminMenu;

    private AdminPermissionChecks(JavaPlugin probe, RustBeds plugin, World world) {
        this.probe = probe;
        this.plugin = plugin;
        this.world = world;
        adminListener = new AdminBedsMenuHandler(plugin);
        renameListener = new BedMenuInputListener(plugin);
        formProvider = (FormProbeProvider) Bukkit.getPluginManager().getPlugin("floodgate");
        formProvider.connect(bedrockAdmin.id);
        var bed = RegistrationQuotaProbe.placeBed(world, 36);
        world.addPluginChunkTicket(bed.getX() >> 4, bed.getZ() >> 4, probe);
        plugin.getBedBlockStore().bind(world.key(), bed.getX(), bed.getY(), bed.getZ(), pointId);
        var points = new PlayerBedsData();
        points.getPlayerBedData().put(pointId, new BedData(BedData.RespawnPointType.BED, "Original",
                Material.RED_BED, "36:100:0", "36:101:0", world.getName(), 0L, true));
        var cold = RegistrationQuotaProbe.placeBed(world, COLD_STAFF_X);
        plugin.getBedBlockStore().bind(world.key(), cold.getX(), cold.getY(), cold.getZ(), coldPointId);
        points.getPlayerBedData().put(coldPointId, new BedData(BedData.RespawnPointType.BED, "Cold staff bed",
                Material.RED_BED, COLD_STAFF_X + ":100:0", COLD_STAFF_X + ":101:0", world.getName(), 0L, false));
        require(plugin.getPlayerBedStore().savePlayerBeds(owner, points), "admin permission fixture saved");
        world.unloadChunkRequest(COLD_STAFF_X >> 4, 0);
        plugin.getConfig().set("exclusive-bed", false);
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world, Consumer<Throwable> finish) {
        var checks = new AdminPermissionChecks(probe, plugin, world);
        var steps = new ArrayDeque<Step>(List.of(
                () -> AdminPermissionPolicyChecks.run(plugin),
                checks::javaOwnerCountPages,
                checks::openJavaRoster,
                checks::closeJavaRoster,
                checks::closeBedrockRoster,
                checks::checkRosterCloses,
                checks::javaMenus,
                checks::javaRevokeTeleport,
                checks::javaOpenGrant,
                checks::javaRevokeGrant,
                checks::javaCloseAndReopen,
                checks::javaDisconnectWithQueuedClick,
                checks::javaAuthorizedAfterReconnect,
                checks::javaOpenGrantBeforeModeChange,
                checks::javaChangeGrantMode,
                checks::javaCheckChangedGrantMode,
                checks::javaSelectUnknownGrantTarget,
                checks::javaCheckUnknownGrantTarget,
                checks::javaSelectOfflineTeleportTarget,
                checks::javaRenameRevokedAfterClick,
                checks::javaRenameRevokedAtCommit,
                checks::javaRenameAuthorized,
                checks::javaRenameCloseAndReopen,
                checks::javaRenameReplacedByMenu,
                checks::javaRenameCloseRevoked,
                checks::bedrockOpenNested,
                checks::bedrockRevokeNested,
                checks::bedrockRevokeTarget,
                checks::bedrockOpenDetailsList,
                checks::bedrockRevokeDetails,
                checks::bedrockRenameOpen,
                checks::bedrockRenameRevoke,
                checks::bedrockRenameReopen,
                checks::bedrockRenameSubmit,
                checks::bedrockRenameCommitted));
        for (SendFailure failure : SendFailure.values()) {
            steps.add(() -> checks.failAdminDelivery(failure));
            steps.add(checks::verifyFailedAdminResponse);
            steps.add(() -> checks.failRenameDelivery(failure));
            steps.add(checks::verifyFailedRenameResponse);
        }
        steps.add(checks::failAdminLookup);
        steps.add(checks::verifyFailedAdminResponse);
        steps.add(checks::dismissAdminMenu);
        steps.add(checks::dismissRenameForm);
        steps.add(checks::verifyDismissedRename);
        checks.runStep(steps, failure -> {
            if (failure != null) {
                finish.accept(failure);
                return;
            }
            Bukkit.getScheduler().runTaskLater(probe, () -> checks.checkColdStaffActions(finish), 220L);
        });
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

    private void javaOwnerCountPages() throws Exception {
        var store = plugin.getPlayerBedStore();
        String point = "a" + UUID.randomUUID().toString().substring(1);
        String extra = UUID.randomUUID().toString();
        var roster = new ArrayList<UUID>();
        for (int index = 1; index <= 90; index++) {
            UUID playerId = new UUID(0L, index);
            roster.add(playerId);
            var saved = new PlayerBedsData();
            saved.getPlayerBedData().put(point,
                    RespawnMenuBudgetChecks.anchorData(world, "Owner budget", 408, index != 1));
            if (index == 1) {
                saved.getPlayerBedData().put(extra,
                        RespawnMenuBudgetChecks.anchorData(world, "Owner budget extra", 1_000_008, true));
            }
            require(store.savePlayerBeds(playerId, saved), "saved owner roster " + index);
        }
        javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
        try (var owned = new RespawnMenuBudgetChecks.ReadCounter(store);
                var registry = new RespawnMenuBudgetChecks.ReadCounter(plugin.getRespawnAnchorStore())) {
            try (var malformed = owned.connection.prepareStatement("""
                    INSERT INTO player_beds
                        (player_uuid, bed_uuid, respawn_point_type, bed_material, bed_coords, bed_spawn_coords, bed_world)
                    SELECT player_uuid, ?, respawn_point_type, bed_material, ?, bed_spawn_coords, bed_world
                    FROM player_beds WHERE player_uuid = ? AND bed_uuid = ?
                    """)) {
                malformed.setString(1, point.toUpperCase(java.util.Locale.ROOT));
                malformed.setString(2, "408:100:8");
                malformed.setString(3, roster.getFirst().toString());
                malformed.setString(4, point);
                require(malformed.executeUpdate() == 1, "inserted case-duplicate saved UUID");
                malformed.setString(1, UUID.randomUUID().toString());
                malformed.setString(2, "malformed");
                require(malformed.executeUpdate() == 1, "inserted invalid saved coordinates");
            }
            AdminBedsMenuHandler.openOwnerMenu(javaAdmin.player, 0);
            var first = javaAdmin.view.getTopInventory();
            require(owned.count == 2 && owned.writes == 0 && registry.count == 0,
                    "owner roster read one discovery and one count query without writes or registry reads");
            requireOwnerRow(first, 0, roster.getFirst(), 1);
            requireOwnerRow(first, 44, roster.get(44), 1);
            int currentReads = owned.count;
            owned.count = 0;
            require(store.getPlayersWithBeds().containsAll(roster), "discovered the complete owner fixture");
            for (UUID id : roster.subList(0, 45)) {
                var snapshot = PlayerUtils.loadPlayerBedsData(Bukkit.getOfflinePlayer(id));
                require(snapshot != null && snapshot.getPlayerBedData().size() == 1,
                        "batched counts matched the prior snapshot count for " + id);
            }
            plugin.getLogger().info("ADMIN_OWNER_ROSTER_BUDGET=90 fixture owners, 45 visible, "
                    + owned.count + " -> " + currentReads + " SQLite reads, 0 registry reads");

            owned.count = owned.writes = 0;
            AdminBedsMenuHandler.openOwnerMenu(javaAdmin.player, 1);
            require(owned.count == 2 && owned.writes == 0 && registry.count == 0,
                    "the next owner page used the same two-read budget");
            requireOwnerRow(javaAdmin.view.getTopInventory(), 0, roster.get(45), 1);
            requireOwnerRow(javaAdmin.view.getTopInventory(), 44, roster.getLast(), 1);
            require(!world.isChunkLoaded(1_000_008 >> 4, 0), "counting a cold saved point did not load terrain");
        } finally {
            try (var reads = new RespawnMenuBudgetChecks.ReadCounter(store);
                    var delete = reads.connection.prepareStatement("DELETE FROM player_beds WHERE player_uuid = ?")) {
                for (UUID id : roster) {
                    delete.setString(1, id.toString());
                    delete.addBatch();
                }
                delete.executeBatch();
            }
        }
    }

    private void requireOwnerRow(Inventory inventory, int slot, UUID owner, int count) {
        var meta = inventory.getItem(slot).getItemMeta();
        String countLine = plugin.message("admin-beds-owner-count", "Beds saved: {1}")
                .replace("{1}", Integer.toString(count));
        require(owner.toString().equals(meta.getPersistentDataContainer().get(PluginKeys.adminOwner(),
                        PersistentDataType.STRING))
                        && meta.lore().stream().map(PlainTextComponentSerializer.plainText()::serialize)
                                .anyMatch(countLine::equals),
                "owner row " + slot + " preserved identity and displayed the valid saved count");
    }

    private void openJavaRoster() {
        javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
        AdminBedsMenuHandler.openOwnerMenu(javaAdmin.player, 0);
        Inventory roster = javaAdmin.view.getTopInventory();
        require(roster.getItem(49).getType() == Material.BLACK_STAINED_GLASS_PANE
                        && roster.getItem(51).getType() == Material.BARRIER
                        && java.util.Arrays.stream(roster.getContents())
                                .filter(item -> item != null && item.getType() == Material.BARRIER).count() == 1,
                "Java staff roster shows one Close in the standard slot");
        adminClick(javaAdmin, 49);
    }

    private void closeJavaRoster() {
        require(javaAdmin.holder() != null && javaAdmin.holder().getViewType() == ViewType.OWNER_LIST,
                "clicking the removed control leaves the Java staff roster open");
        adminClick(javaAdmin, 51);
    }

    private void closeBedrockRoster() throws Exception {
        bedrockAdmin.permission = RustBeds.ADMIN_PERMISSION;
        AdminBedsMenuHandler.openOwnerMenu(bedrockAdmin.player, 0);
        Form form = formProvider.currentForm(bedrockAdmin.id);
        require(form instanceof SimpleForm, "Bedrock staff roster opens a simple form");
        String payload = FormDefinitions.instance().codecFor(form).jsonData(form);
        var buttons = new Gson().fromJson(payload, JsonObject.class).getAsJsonArray("buttons");
        String closeText = plugin.message("manage-menu-close", "Close menu") + "\n"
                + plugin.message("manage-menu-close-lore", "Close the beds management menu.");
        var closeButtons = new ArrayList<Integer>();
        for (int index = 0; index < buttons.size(); index++) {
            if (closeText.equals(buttons.get(index).getAsJsonObject().get("text").getAsString())) {
                closeButtons.add(index);
            }
        }
        require(closeButtons.size() == 1, "serialized Bedrock staff roster shows one Close");
        bedrockAdmin.onClose = () -> {};
        formProvider.respond(bedrockAdmin.id, form, closeButtons.getFirst().toString());
    }

    private void checkRosterCloses() {
        require(javaAdmin.holder() == null, "the standard Close closed the Java staff roster");
        require(bedrockAdmin.onClose == null && formProvider.currentForm(bedrockAdmin.id) == null,
                "the serialized Close choice dispatched the Bedrock roster close action");
    }

    private void javaMenus() throws Exception {
        javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
        AdminBedsMenuHandler.openOwnerMenu(javaAdmin.player, 0);
        require(javaAdmin.holder().getViewType() == ViewType.OWNER_LIST, "current alias opens the Java admin menu");
        openActions(javaAdmin);
        InventoryView actionView = javaAdmin.view;
        adminClick(javaAdmin, 14);
        adminClick(javaAdmin, 14);
        adminClick(javaAdmin, 15);
        require(javaAdmin.view == actionView, "rapid admin clicks keep the current view during the transaction");
    }

    private void javaRevokeTeleport() {
        require(javaAdmin.holder().getViewType() == ViewType.TELEPORT_TARGET_LIST, "first admin selection wins");
        revokedMenu = javaAdmin.holder();
        adminClick(javaAdmin, 49);
        javaAdmin.permission = null;
    }

    private void javaOpenGrant() {
        require(!revokedMenu.isValid() && javaAdmin.denied(), "permission lost before dispatch invalidated admin view");
        javaAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        openActions(javaAdmin);
        adminClick(javaAdmin, 15);
    }

    private void javaRevokeGrant() {
        require(javaAdmin.holder().getViewType() == ViewType.GRANT_TARGET_LIST, "legacy alias opens nested grant");
        javaAdmin.view.getTopInventory().setItem(0, recipientItem());
        revokedMenu = javaAdmin.holder();
        adminClick(javaAdmin, 0);
        javaAdmin.permission = null;
    }

    private void javaCloseAndReopen() throws Exception {
        require(!revokedMenu.isValid() && javaAdmin.denied(), "Java nested grant rejects revocation at dispatch");
        require(plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null, "Java denied grant wrote no owner");

        javaAdmin.permission = RustBeds.LEGACY_ADMIN_PERMISSION;
        openActions(javaAdmin);
        adminClick(javaAdmin, 12);
        javaAdmin.close();
        openActions(javaAdmin);
        reopenedView = javaAdmin.view;
    }

    private void javaDisconnectWithQueuedClick() {
        require(javaAdmin.view == reopenedView && javaAdmin.teleports == 0,
                "the closed admin selection cannot teleport after reopening");
        adminClick(javaAdmin, 12);
        javaAdmin.connected = false;
    }

    private void javaAuthorizedAfterReconnect() {
        require(javaAdmin.view == reopenedView && javaAdmin.teleports == 0,
                "a stale connection does not dispatch an admin selection even if the UUID is online");
        javaAdmin.connected = true;
        adminClick(javaAdmin, 12);
        adminClick(javaAdmin, 12);
    }

    private void javaOpenGrantBeforeModeChange() {
        openActions(javaAdmin);
        adminClick(javaAdmin, 15);
    }

    private void javaChangeGrantMode() {
        require(javaAdmin.holder().getViewType() == ViewType.GRANT_TARGET_LIST, "opened the copy recipient list");
        javaAdmin.view.getTopInventory().setItem(0, recipientItem());
        adminClick(javaAdmin, 0);
        plugin.getConfig().set("exclusive-bed", true);
    }

    private void javaCheckChangedGrantMode() throws Exception {
        require(javaAdmin.holder().getViewType() == ViewType.ACTIONS
                        && javaAdmin.messages.getLast().contains("settings have changed"),
                "the stale copy view returns to actions after the mode changes");
        require(plugin.getPlayerBedStore().readOwnedPoint(owner, pointId) != null
                        && plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null,
                "the old copy action does not transfer ownership");
        plugin.getConfig().set("exclusive-bed", false);
        adminClick(javaAdmin, 15);
    }

    private void javaSelectUnknownGrantTarget() {
        require(javaAdmin.holder().getViewType() == ViewType.GRANT_TARGET_LIST, "opened a fresh grant view");
        javaAdmin.view.getTopInventory().setItem(0, recipientItem());
        adminClick(javaAdmin, 0);
    }

    private void javaCheckUnknownGrantTarget() throws Exception {
        require(javaAdmin.holder().getViewType() == ViewType.ACTIONS
                        && javaAdmin.messages.getLast().contains("Player not found"),
                "a stale grant row cannot give a point to an unknown player");
        require(plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null, "unknown target wrote no ownership");
        adminClick(javaAdmin, 14);
    }

    private void javaSelectOfflineTeleportTarget() {
        require(javaAdmin.holder().getViewType() == ViewType.TELEPORT_TARGET_LIST, "opened teleport target view");
        javaAdmin.view.getTopInventory().setItem(0, recipientItem());
        adminClick(javaAdmin, 0);
    }

    private void javaRenameRevokedAfterClick() throws Exception {
        require(javaAdmin.teleports == 1, "the two authorized clicks dispatch a single teleport, got "
                + javaAdmin.teleports + " after " + javaAdmin.messages);
        require(javaAdmin.holder().getViewType() == ViewType.TELEPORT_TARGET_LIST
                        && javaAdmin.messages.getLast().contains("Player not found"),
                "the offline teleport target is rejected and the list is refreshed");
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
        javaAdmin.renameText = "Later text";
        renameClick(javaAdmin);
        requireName("Original");
    }

    private void javaRenameCloseAndReopen() throws Exception {
        requireName("Authorized Java name");
        setAnvil(javaAdmin, "Discarded old rename");
        renameClick(javaAdmin);
        javaAdmin.close();
        setAnvil(javaAdmin, "Replacement prompt");
        reopenedView = javaAdmin.view;
    }

    private void javaRenameReplacedByMenu() throws Exception {
        requireName("Authorized Java name");
        require(javaAdmin.view == reopenedView && prompts().containsKey(javaAdmin.id),
                "the closed rename cannot submit or replace the new prompt");
        renameClick(javaAdmin);
        javaAdmin.close();
        openActions(javaAdmin);
        reopenedView = javaAdmin.view;
    }

    private void javaRenameCloseRevoked() throws Exception {
        requireName("Authorized Java name");
        require(javaAdmin.view == reopenedView && !prompts().containsKey(javaAdmin.id),
                "the cancelled rename cannot reopen over another menu");
        setAnvil(javaAdmin, "Cancelled Java name");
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

    private void bedrockOpenDetailsList() throws Exception {
        requireNoBedrockView();
        require(plugin.getPlayerBedStore().readOwnedPoint(recipient, pointId) == null,
                "Bedrock denied nested grant added no owner");
        bedrockAdmin.permission = RustBeds.ADMIN_PERMISSION;
        formProvider.respond(bedrockAdmin.id, staleForm, "0");
        AdminBedsMenuHandler.openOwnerBedsMenu(bedrockAdmin.player, owner, 0);
    }

    private void bedrockRevokeDetails() throws Exception {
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

    private void failAdminDelivery(SendFailure failure) throws Exception {
        bedrockAdmin.messages.clear();
        formProvider.failNextSend(bedrockAdmin.id, failure);
        openActions(bedrockAdmin);
        requireAdminDeliveryFailure();
        Form failed = formProvider.takeFailedForm(bedrockAdmin.id);
        choose(bedrockAdmin, failed, "Rename point");
        formProvider.respond(bedrockAdmin.id, failed, "");
    }

    private void failAdminLookup() throws Exception {
        openActions(bedrockAdmin);
        Form previous = formProvider.currentForm(bedrockAdmin.id);
        bedrockAdmin.messages.clear();
        formProvider.failLookup(bedrockAdmin.id);
        AdminBedsMenuHandler.openOwnerMenu(bedrockAdmin.player, 0);
        requireAdminDeliveryFailure();
        choose(bedrockAdmin, previous, "Rename point");
    }

    private void requireAdminDeliveryFailure() {
        require(formProvider.currentForm(bedrockAdmin.id) == null && bedrockAdmin.holder() == null,
                "a failed admin form is closed");
        require(bedrockAdmin.messages.size() == 1 && bedrockAdmin.messages.getFirst().contains("/beds admin"),
                "a failed admin form shows how to retry");
    }

    private void verifyFailedAdminResponse() throws Exception {
        requireAdminDeliveryFailure();
        require(!prompts().containsKey(bedrockAdmin.id), "a late admin response did not open rename");
    }

    private void failRenameDelivery(SendFailure failure) throws Exception {
        bedrockAdmin.messages.clear();
        formProvider.failNextSend(bedrockAdmin.id, failure);
        BedMenuInputListener.beginRenamePrompt(bedrockAdmin.player, owner, pointId, 0, "Authorized Bedrock name");
        Form failed = formProvider.takeFailedForm(bedrockAdmin.id);
        require(failed instanceof CustomForm && !prompts().containsKey(bedrockAdmin.id),
                "a failed rename form invalidates its prompt");
        recoveredAdminMenu = formProvider.currentForm(bedrockAdmin.id);
        require(recoveredAdminMenu instanceof SimpleForm, "a failed rename returns to the admin action menu");
        formProvider.respond(bedrockAdmin.id, failed, "[\"Late failed rename\"]");
        formProvider.respond(bedrockAdmin.id, failed, "");
    }

    private void verifyFailedRenameResponse() throws Exception {
        requireName("Authorized Bedrock name");
        require(formProvider.currentForm(bedrockAdmin.id) == recoveredAdminMenu && !prompts().containsKey(bedrockAdmin.id),
                "late rename callbacks left the recovered menu and prompt state intact");
        require(bedrockAdmin.messages.size() == 1 && bedrockAdmin.messages.getFirst().contains("Choose Rename to try again"),
                "a failed rename shows a retry message");
    }

    private void dismissAdminMenu() throws Exception {
        bedrockAdmin.messages.clear();
        openActions(bedrockAdmin);
        formProvider.respond(bedrockAdmin.id, formProvider.currentForm(bedrockAdmin.id), "");
    }

    private void dismissRenameForm() throws Exception {
        require(formProvider.currentForm(bedrockAdmin.id) == null && bedrockAdmin.messages.isEmpty(),
                "dismissing admin silently closes the form");
        BedMenuInputListener.beginRenamePrompt(bedrockAdmin.player, owner, pointId, 0, "Authorized Bedrock name");
        Form rename = formProvider.currentForm(bedrockAdmin.id);
        require(rename instanceof CustomForm, "a retry opens the rename form");
        formProvider.respond(bedrockAdmin.id, rename, "");
    }

    private void verifyDismissedRename() throws Exception {
        requireName("Authorized Bedrock name");
        require(formProvider.currentForm(bedrockAdmin.id) instanceof SimpleForm && !prompts().containsKey(bedrockAdmin.id),
                "dismissing rename clears the prompt and returns to its parent menu");
        require(bedrockAdmin.messages.equals(List.of("Renaming cancelled.")), "rename dismissal shows cancellation");
        probe.getLogger().info("BEDROCK_ADMIN_RENAME_DELIVERY_PROBE_PASSED");
    }

    private void after(long ticks, Consumer<Throwable> finish, Step step) {
        Bukkit.getScheduler().runTaskLater(probe, () -> {
            try {
                step.run();
            } catch (Exception | AssertionError failure) {
                finish.accept(failure);
            }
        }, ticks);
    }

    private void checkColdStaffActions(Consumer<Throwable> finish) {
        after(1L, finish, () -> {
            require(!world.isChunkLoaded(COLD_STAFF_X >> 4, 0), "existing staff chunk cooled before the test");
            javaAdmin.permission = RustBeds.ADMIN_PERMISSION;
            AdminBedsMenuHandler.openOwnerBedsMenu(javaAdmin.player, owner, 0);
            after(15L, finish, () -> {
                var bed = javaAdmin.view.getTopInventory().getItem(1);
                require(bed.getType() == Material.RED_BED && bed.getItemMeta().getLore().stream()
                                .anyMatch(line -> line.contains("Click to manage")),
                        "staff list verified the remote bed on open");
                AdminBedsMenuHandler.openActionMenu(javaAdmin.player, owner, 0, coldPointId);
                after(15L, finish, () -> verifyStaffPreview(finish));
            });
        });
    }

    private void verifyStaffPreview(Consumer<Throwable> finish) {
        var inventory = javaAdmin.view.getTopInventory();
        require(inventory.getItem(10).getType() == Material.NAME_TAG
                        && inventory.getItem(12).getType() == Material.ENDER_PEARL
                        && inventory.getItem(13).getType() == Material.RED_BED
                        && inventory.getItem(13).getItemMeta().getLore().stream().anyMatch(line -> line.contains("Ready"))
                        && inventory.getItem(14).getType() == Material.PLAYER_HEAD
                        && inventory.getItem(15).getType() == Material.CHEST
                        && inventory.getItem(16).getType() == Material.BARRIER
                        && inventory.getItem(18).getType() == Material.ARROW,
                "staff actions preserved slots and showed the verified bed");
        world.unloadChunkRequest(COLD_STAFF_X >> 4, 0);
        after(220L, finish, () -> {
            require(!world.isChunkLoaded(COLD_STAFF_X >> 4, 0), "staff bed cooled after preview");
            int previousTeleports = javaAdmin.teleports;
            adminClick(javaAdmin, 12);
            Bukkit.getScheduler().runTask(probe, () -> javaAdmin.permission = null);
            after(260L, finish, () -> {
                require(javaAdmin.teleports == previousTeleports && javaAdmin.denied(),
                        "a cold staff selection rechecked permission after loading");
                require(!world.isChunkLoaded(COLD_STAFF_X >> 4, 0), "cooled staff fixture again");
                bedrockAdmin.permission = RustBeds.ADMIN_PERMISSION;
                AdminBedsMenuHandler.openActionMenu(bedrockAdmin.player, owner, 0, coldPointId);
                after(15L, finish, () -> verifyBedrockPreview(finish));
            });
        });
    }

    private void verifyBedrockPreview(Consumer<Throwable> finish) throws Exception {
        SimpleForm form = (SimpleForm) formProvider.currentForm(bedrockAdmin.id);
        require(form.buttons().get(2).image().data().endsWith("bed_red"), "Bedrock preview verified the live bed");
        int oldCount = bedrockAdmin.teleports;
        choose(bedrockAdmin, "Teleport to bed");
        after(110L, finish, () -> {
            require(bedrockAdmin.teleports == oldCount + 1, "cold Bedrock staff choice verified and teleported");
            finish.accept(null);
        });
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
        choose(admin, formProvider.currentForm(admin.id), text);
    }

    private void choose(TestPlayer admin, Form form, String text) throws Exception {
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
        admin.renameText = input;
        AnvilView view = (AnvilView) admin.view(anvil, true);
        admin.replaceView(view, InventoryCloseEvent.Reason.OPEN_NEW);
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

    private final class TestPlayer {
        private final UUID id = UUID.randomUUID();
        private final List<String> messages = new ArrayList<>();
        private InventoryView view;
        private String permission;
        private String renameText;
        private boolean connected = true;
        private Runnable onClose;
        private int teleports;
        private final Inventory idle = (Inventory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {Inventory.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getType" -> InventoryType.CRAFTING;
                    case "getHolder" -> null;
                    default -> throw new UnsupportedOperationException(method.toString());
                });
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
                    case "isConnected" -> connected;
                    case "hasPermission", "isPermissionSet" -> args[0].equals(permission);
                    case "getInventory" -> inventory;
                    case "getOpenInventory" -> view;
                    case "openInventory" -> replaceView(view((Inventory) args[0], false), InventoryCloseEvent.Reason.OPEN_NEW);
                    case "closeInventory" -> { close(); yield null; }
                    case "teleport" -> { teleports++; yield true; }
                    case "sendMessage" -> { messages.add(ChatColor.stripColor(String.valueOf(args[0]))); yield null; }
                    default -> throw new UnsupportedOperationException(method.toString());
                });
        TestPlayer() {
            view = view(idle, false);
        }

        InventoryView view(Inventory top, boolean anvil) {
            Class<?> type = anvil ? AnvilView.class : InventoryView.class;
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
            replaceView(view(idle, false), InventoryCloseEvent.Reason.PLAYER);
            if (onClose != null) {
                Runnable callback = onClose;
                onClose = null;
                callback.run();
            }
        }

        InventoryView replaceView(InventoryView replacement, InventoryCloseEvent.Reason reason) {
            InventoryView previous = view;
            view = replacement;
            var close = new InventoryCloseEvent(previous, reason);
            adminListener.onMenuClose(close);
            renameListener.onAnvilClose(close);
            return view;
        }

        AdminBedsMenuHolder holder() {
            return view.getTopInventory().getHolder() instanceof AdminBedsMenuHolder holder ? holder : null;
        }

        boolean denied() {
            return !messages.isEmpty() && messages.getLast().contains("do not have permission");
        }
    }
}
