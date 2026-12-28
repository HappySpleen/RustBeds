package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.gui.AdminBedsMenuHolder;
import me.happy.rustbeds.gui.BedMenuEntry;
import me.happy.rustbeds.gui.BedStatus;
import me.happy.rustbeds.gui.BedrockMenus.Delivery;
import me.happy.rustbeds.gui.RespawnPointMenuLore;
import me.happy.rustbeds.gui.MenuItems;
import me.happy.rustbeds.listeners.JavaMenuClicks.Selection;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.BedsUtils.Presence;
import me.happy.rustbeds.utils.BedsUtils.PointInspection;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipChange;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipStatus;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.PluginKeys;
import me.happy.rustbeds.utils.TeleportUtils;
import me.happy.rustbeds.utils.TeleportUtils.Outcome;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.logging.Level;

import static me.happy.rustbeds.gui.MenuItems.createActionItem;
import static me.happy.rustbeds.gui.MenuItems.createControlItem;
import static me.happy.rustbeds.gui.MenuItems.fillBottomRow;
import static me.happy.rustbeds.gui.MenuItems.fillInventory;
import static me.happy.rustbeds.utils.BedsUtils.inspectLoadedRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.waitForPointPresence;
import static me.happy.rustbeds.utils.BedsUtils.removePlayerBed;
import static me.happy.rustbeds.utils.PlayerUtils.isKnownPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.loadPlayerBedsData;
import static me.happy.rustbeds.utils.PlayerUtils.sendLegacyImportFailure;
import static me.happy.rustbeds.utils.PlayerUtils.sendStorageFailure;

public class AdminBedsMenuHandler implements Listener {
    private static final int LIST_SIZE = 54;
    private static final int ACTION_SIZE = 27;
    private static final int PAGE_SIZE = 45;

    private static final int PREVIOUS_PAGE_SLOT = 45;
    private static final int INFO_SLOT = 47;
    private static final int PRIMARY_ACTION_SLOT = 49;
    private static final int CLOSE_SLOT = 51;
    private static final int NEXT_PAGE_SLOT = 53;

    private static final int ACTION_RENAME_SLOT = 10;
    private static final int ACTION_TELEPORT_SELF_SLOT = 12;
    private static final int ACTION_PREVIEW_SLOT = 13;
    private static final int ACTION_TELEPORT_OTHER_SLOT = 14;
    private static final int ACTION_GRANT_SLOT = 15;
    private static final int ACTION_REMOVE_SLOT = 16;
    private static final int ACTION_BACK_SLOT = 18;

    private static RustBeds plugin;
    private static final Map<UUID, Object> displayRequests = new WeakHashMap<>();
    private final JavaMenuClicks javaClicks = new JavaMenuClicks();

    public AdminBedsMenuHandler(RustBeds plugin) {
        AdminBedsMenuHandler.plugin = plugin;
    }

    public static void openOwnerMenu(Player admin, int requestedPage) {
        if (!canOpenAdminMenu(admin)) {
            return;
        }

        List<OfflinePlayer> visibleOwners;
        Map<UUID, Integer> counts;
        int totalPages;
        int page;
        try {
            List<OfflinePlayer> owners = getOwnerCandidates();
            totalPages = Math.max(1, Math.ceilDiv(owners.size(), PAGE_SIZE));
            page = Math.clamp(requestedPage, 0, totalPages - 1);
            int start = page * PAGE_SIZE;
            visibleOwners = owners.subList(start, Math.min(start + PAGE_SIZE, owners.size()));
            counts = plugin.getPlayerBedStore().countValidOwnedPoints(
                    visibleOwners.stream().map(OfflinePlayer::getUniqueId).toList());
        } catch (SQLException exception) {
            sendStorageFailure(admin, exception);
            return;
        }
        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(),
                AdminBedsMenuHolder.ViewType.OWNER_LIST, page, 0, null, null);
        String title = plugin.message("admin-beds-title", "Admin beds");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderOwnerMenu(inventory, visibleOwners, counts, page, totalPages);
        presentMenu(admin, holder, title, INFO_SLOT);
    }

    public static void openOwnerBedsMenu(Player admin, UUID ownerId, int requestedPage) {
        openOwnerBedsMenu(admin, ownerId, requestedPage, false);
    }

    private static void openOwnerBedsMenu(Player admin, UUID ownerId, int requestedPage, boolean details) {
        if (!canOpenAdminMenu(admin)) {
            return;
        }
        OfflinePlayer owner = getOwner(ownerId);
        if (owner == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        OwnerBedPage ownerPage = getOwnerBedPage(owner, requestedPage);
        if (ownerPage.entries().isEmpty()) {
            admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-owner-no-beds",
                    "That player has no saved beds."));
            openOwnerMenu(admin, 0);
            return;
        }

        Runnable render = () -> renderOwnerPage(admin, ownerId, owner, ownerPage, details);
        if (!waitForAdminDisplay(admin, ownerPage.entries(), render)) {
            render.run();
        }
    }

    private static boolean waitForAdminDisplay(Player admin, List<BedMenuEntry> entries, Runnable render) {
        Object request = new Object();
        displayRequests.put(admin.getUniqueId(), request);
        var view = admin.getOpenInventory();
        var sameForm = plugin.getBedrockMenus().captureView(admin);
        var config = plugin.getConfig();
        BooleanSupplier current = () -> admin.isConnected() && displayRequests.get(admin.getUniqueId()) == request
                && admin.getOpenInventory() == view && sameForm.getAsBoolean() && plugin.getConfig() == config
                && plugin.hasAdminPermission(admin) && RespawnMenuHandler.canOpenManagement(admin);
        return BedMenuEntry.waitForVisiblePoints(entries, false, current, entry -> {
            var inspection = inspectLoadedRespawnPoint(entry.bedData(), entry.uuid());
            var data = inspection.blockData();
            return entry.withObservation(resolveStatus(inspection), 0L, data,
                    BedMenuEntry.observeStrawUses(plugin, entry.uuid(), entry.bedData(),
                            data == null ? null : data.getMaterial()));
        }, render);
    }

    private static void renderOwnerPage(Player admin, UUID ownerId, OfflinePlayer owner, OwnerBedPage ownerPage,
            boolean details) {
        int page = ownerPage.page();
        List<BedMenuEntry> entries = ownerPage.entries();
        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(), AdminBedsMenuHolder.ViewType.BED_LIST,
                page, 0, ownerId, null);
        String title = plugin.message("admin-beds-owner-title", "Player beds");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderOwnerBedsMenu(inventory, owner, entries, page, ownerPage.totalPages());
        presentMenu(admin, holder, title, INFO_SLOT,
                slot -> slot < entries.size() ? entries.get(slot) : null,
                details, showDetails -> openOwnerBedsMenu(admin, ownerId, page, showDetails));
    }

    public static void openActionMenu(Player admin, UUID ownerId, int returnPage, String bedUuid) {
        openActionMenu(admin, ownerId, returnPage, bedUuid, false);
    }

    private static void openActionMenu(Player admin, UUID ownerId, int returnPage, String bedUuid, boolean details) {
        if (!canOpenAdminMenu(admin)) {
            return;
        }
        OfflinePlayer owner = getOwner(ownerId);
        if (owner == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        BedMenuEntry entry = getOwnerBedEntry(owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, returnPage);
            return;
        }

        var entries = new ArrayList<>(List.of(entry));
        Runnable render = () -> renderAdminActions(admin, ownerId, owner, returnPage, bedUuid, entries.getFirst(), details);
        if (!waitForAdminDisplay(admin, entries, render)) {
            render.run();
        }
    }

    private static void renderAdminActions(Player admin, UUID ownerId, OfflinePlayer owner, int returnPage,
            String bedUuid, BedMenuEntry entry, boolean details) {
        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(), AdminBedsMenuHolder.ViewType.ACTIONS,
                returnPage, 0, ownerId, bedUuid);
        String title = formatActionMenuTitle(entry);
        Inventory inventory = MenuItems.createInventory(holder, ACTION_SIZE, title);
        holder.setInventory(inventory);

        renderActionMenu(inventory, owner, entry);
        presentMenu(admin, holder, title, ACTION_PREVIEW_SLOT,
                slot -> slot == ACTION_PREVIEW_SLOT ? entry : null,
                details, showDetails -> openActionMenu(admin, ownerId, returnPage, bedUuid, showDetails));
    }

    private static void openTeleportTargetMenu(Player admin, UUID ownerId, String bedUuid, int returnPage,
            int requestedPage) {
        OfflinePlayer owner = getOwner(ownerId);
        if (owner == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        BedMenuEntry entry = getOwnerBedEntry(owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, returnPage);
            return;
        }

        List<Player> targets = getTeleportTargets(admin);
        int totalPages = Math.max(1, (int) Math.ceil(targets.size() / (double) PAGE_SIZE));
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(),
                AdminBedsMenuHolder.ViewType.TELEPORT_TARGET_LIST, page, returnPage, ownerId, bedUuid);
        String title = plugin.message("admin-beds-teleport-title", "Teleport player");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderTeleportTargetMenu(inventory, owner, entry, targets, page, totalPages);
        presentMenu(admin, holder, title, INFO_SLOT);
    }

    private static void openGrantTargetMenu(Player admin, UUID ownerId, String bedUuid, int returnPage,
            int requestedPage) {
        OfflinePlayer owner = getOwner(ownerId);
        if (owner == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        BedMenuEntry entry = getOwnerBedEntry(owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, returnPage);
            return;
        }

        List<OfflinePlayer> targets;
        try {
            targets = PlayerUtils.getKnownPlayerTargets(ownerId, bedUuid);
        } catch (SQLException exception) {
            sendStorageFailure(admin, exception);
            return;
        }
        int totalPages = Math.max(1, (int) Math.ceil(targets.size() / (double) PAGE_SIZE));
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(),
                AdminBedsMenuHolder.ViewType.GRANT_TARGET_LIST, page, returnPage, ownerId, bedUuid,
                plugin.getConfig().getBoolean("exclusive-bed"));
        String title = plugin.message("admin-beds-give-title", "Give respawn point");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderGrantTargetMenu(inventory, owner, entry, targets, page, totalPages, holder.transfersOwnership());
        presentMenu(admin, holder, title, INFO_SLOT);
    }

    private static void presentMenu(Player admin, AdminBedsMenuHolder holder, String title, int informationSlot) {
        presentMenu(admin, holder, title, informationSlot, slot -> null, false, null);
    }

    private static void presentMenu(Player admin, AdminBedsMenuHolder holder, String title, int informationSlot,
            IntFunction<BedMenuEntry> pointAtSlot, boolean details, Consumer<Boolean> openPointView) {
        Inventory inventory = holder.getInventory();
        Delivery delivery = plugin.getBedrockMenus().open(admin, inventory, title, informationSlot, holder,
                pointAtSlot, () -> canUseAdminView(admin, holder),
                slot -> {
                    Selection selection = readSelection(holder, slot, inventory.getItem(slot));
                    if (selection != null) {
                        selectMenuSlot(admin, holder, selection);
                    }
                }, () -> {}, details, openPointView);
        switch (delivery) {
            case SENT -> { }
            case UNSUPPORTED -> admin.openInventory(inventory);
            case FAILED -> {
                holder.invalidate();
                admin.sendMessage(ChatColor.RED + plugin.message("bedrock-admin-menu-failed",
                        "Could not open the Bedrock admin menu. Use /beds admin to try again."));
            }
        }
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent event) {
        InventoryView view = event.getView();
        if (!(view.getTopInventory().getHolder(false) instanceof AdminBedsMenuHolder holder)) {
            return;
        }

        event.setCancelled(true);
        if (event.getRawSlot() < 0 || event.getRawSlot() >= view.getTopInventory().getSize()
                || !(event.getWhoClicked() instanceof Player admin)
                || admin.getOpenInventory() != view || !canUseAdminView(admin, holder)) {
            return;
        }

        Selection selection = readSelection(holder, event.getRawSlot(), event.getCurrentItem());
        if (selection != null) {
            javaClicks.queue(plugin, admin, view, () -> {
                if (view.getTopInventory().getHolder(false) == holder) {
                    selectMenuSlot(admin, holder, selection);
                }
            });
        }
    }

    @EventHandler
    public void onMenuClose(InventoryCloseEvent event) {
        javaClicks.discard(event.getView());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        plugin.getBedrockMenus().discardResponse(event.getPlayer().getUniqueId());
    }

    private static Selection readSelection(AdminBedsMenuHolder holder, int slot, ItemStack item) {
        var viewType = holder.getViewType();
        if (viewType == AdminBedsMenuHolder.ViewType.ACTIONS) {
            return switch (slot) {
                case ACTION_TELEPORT_SELF_SLOT, ACTION_TELEPORT_OTHER_SLOT, ACTION_GRANT_SLOT ->
                        item == null || item.getType() == Material.GRAY_DYE ? null : new Selection(slot, holder.getBedUuid());
                case ACTION_RENAME_SLOT, ACTION_REMOVE_SLOT, ACTION_BACK_SLOT -> new Selection(slot, holder.getBedUuid());
                default -> null;
            };
        }

        if (slot == PREVIOUS_PAGE_SLOT || slot == NEXT_PAGE_SLOT || slot == CLOSE_SLOT
                || (slot == PRIMARY_ACTION_SLOT && viewType != AdminBedsMenuHolder.ViewType.OWNER_LIST)) {
            return new Selection(slot, null);
        }
        if (item == null || !item.hasItemMeta()) {
            return null;
        }

        var key = switch (viewType) {
            case OWNER_LIST -> PluginKeys.adminOwner();
            case BED_LIST -> PluginKeys.adminBed();
            case TELEPORT_TARGET_LIST, GRANT_TARGET_LIST -> PluginKeys.adminTarget();
            case ACTIONS -> throw new IllegalStateException("Admin action selections use the holder's point ID");
        };
        String rowId = item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
        return rowId == null ? null : new Selection(slot, rowId);
    }

    private static void selectMenuSlot(Player admin, AdminBedsMenuHolder holder, Selection selection) {
        if (!canUseAdminView(admin, holder)) {
            return;
        }
        int slot = selection.slot();
        String rowId = selection.rowId();
        switch (holder.getViewType()) {
            case OWNER_LIST -> handleOwnerListClick(admin, slot, rowId, holder);
            case BED_LIST -> handleBedListClick(admin, slot, rowId, holder);
            case ACTIONS -> handleActionMenuClick(admin, slot, rowId, holder);
            case TELEPORT_TARGET_LIST -> handleTeleportTargetMenuClick(admin, slot, rowId, holder);
            case GRANT_TARGET_LIST -> handleGrantTargetMenuClick(admin, slot, rowId, holder);
        }
    }

    private static boolean canOpenAdminMenu(Player admin) {
        if (!RespawnMenuHandler.canOpenManagement(admin)) {
            return false;
        }
        if (plugin.hasAdminPermission(admin)) {
            return true;
        }
        if (admin.getOpenInventory().getTopInventory().getHolder() instanceof AdminBedsMenuHolder holder
                && holder.getViewerId().equals(admin.getUniqueId())) {
            invalidateAdminView(admin, holder);
        }
        sendPermissionDenied(admin);
        return false;
    }

    private static boolean canUseAdminView(Player admin, AdminBedsMenuHolder holder) {
        if (!admin.isConnected() || !holder.isValid() || !holder.getViewerId().equals(admin.getUniqueId())
                || !RespawnMenuHandler.canOpenManagement(admin)) {
            return false;
        }
        if (plugin.hasAdminPermission(admin)) {
            return true;
        }
        invalidateAdminView(admin, holder);
        sendPermissionDenied(admin);
        return false;
    }

    private static void invalidateAdminView(Player admin, AdminBedsMenuHolder holder) {
        holder.invalidate();
        plugin.getBedrockMenus().close(admin.getUniqueId(), holder);
        InventoryView view = admin.getOpenInventory();
        if (view.getTopInventory().getHolder(false) == holder) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (admin.isOnline() && admin.isConnected() && admin.getOpenInventory() == view) {
                    admin.closeInventory();
                }
            });
        }
    }

    static void sendPermissionDenied(Player admin) {
        admin.sendMessage(ChatColor.RED + plugin.message("admin-beds-no-permission",
                "You do not have permission to use this command."));
    }

    private static void handleOwnerListClick(Player admin, int slot, String rowId, AdminBedsMenuHolder holder) {
        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> openOwnerMenu(admin, holder.getPage() - 1);
            case CLOSE_SLOT -> admin.closeInventory();
            case NEXT_PAGE_SLOT -> openOwnerMenu(admin, holder.getPage() + 1);
            default -> {
                UUID ownerId = parseUuid(rowId);
                if (ownerId == null) {
                    return;
                }

                openOwnerBedsMenu(admin, ownerId, 0);
            }
        }
    }

    private static void handleBedListClick(Player admin, int slot, String rowId, AdminBedsMenuHolder holder) {
        UUID ownerId = holder.getOwnerId();
        if (ownerId == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> openOwnerBedsMenu(admin, ownerId, holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT -> openOwnerMenu(admin, 0);
            case CLOSE_SLOT -> admin.closeInventory();
            case NEXT_PAGE_SLOT -> openOwnerBedsMenu(admin, ownerId, holder.getPage() + 1);
            default -> {
                openActionMenu(admin, ownerId, holder.getPage(), rowId);
            }
        }
    }

    private static void handleActionMenuClick(Player admin, int slot, String bedUuid, AdminBedsMenuHolder holder) {
        UUID ownerId = holder.getOwnerId();
        if (ownerId == null || bedUuid == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        OfflinePlayer owner = getOwner(ownerId);
        if (owner == null) {
            openOwnerMenu(admin, 0);
            return;
        }
        if (slot == ACTION_TELEPORT_SELF_SLOT) {
            if (!teleportFromMenu(admin, admin, owner, bedUuid, holder, admin::closeInventory)) {
                openActionMenu(admin, ownerId, holder.getPage(), bedUuid);
            }
            return;
        }

        switch (slot) {
            case ACTION_BACK_SLOT -> openOwnerBedsMenu(admin, ownerId, holder.getPage());
            case ACTION_RENAME_SLOT -> {
                BedMenuEntry entry = getOwnerBedEntry(owner, bedUuid);
                if (entry == null) {
                    sendGrantSourceMissing(admin);
                    openOwnerBedsMenu(admin, ownerId, holder.getPage());
                    return;
                }
                BedMenuInputListener.beginRenamePrompt(admin, ownerId, bedUuid, holder.getPage(), entry.displayName());
            }
            case ACTION_TELEPORT_OTHER_SLOT -> openTeleportTargetMenu(admin, ownerId, bedUuid, holder.getPage(), 0);
            case ACTION_GRANT_SLOT -> openGrantTargetMenu(admin, ownerId, bedUuid, holder.getPage(), 0);
            case ACTION_REMOVE_SLOT -> {
                try {
                    BedData removedPoint = removePlayerBed(bedUuid, owner);
                    if (removedPoint != null) {
                        AuditLog.logAdminRemove(admin, owner, bedUuid, removedPoint);
                        admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-remove-success",
                                "Removed {1}'s saved bed.").replace("{1}", PlayerUtils.getOfflinePlayerName(owner)));
                    }
                } catch (SQLException exception) {
                    sendStorageFailure(admin, exception);
                    return;
                }
                openOwnerBedsMenu(admin, ownerId, holder.getPage());
            }
            default -> {
            }
        }
    }

    private static void handleTeleportTargetMenuClick(Player admin, int slot, String rowId,
            AdminBedsMenuHolder holder) {
        UUID ownerId = holder.getOwnerId();
        String bedUuid = holder.getBedUuid();
        if (ownerId == null || bedUuid == null) {
            openOwnerMenu(admin, 0);
            return;
        }

        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> openTeleportTargetMenu(admin, ownerId, bedUuid, holder.getContextPage(),
                    holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT -> openActionMenu(admin, ownerId, holder.getContextPage(), bedUuid);
            case CLOSE_SLOT -> admin.closeInventory();
            case NEXT_PAGE_SLOT -> openTeleportTargetMenu(admin, ownerId, bedUuid, holder.getContextPage(),
                    holder.getPage() + 1);
            default -> {
                UUID targetId = parseUuid(rowId);
                if (targetId == null) {
                    return;
                }

                OfflinePlayer owner = getOwner(ownerId);
                Player target = Bukkit.getPlayer(targetId);
                if (owner == null) {
                    openOwnerMenu(admin, 0);
                    return;
                }
                if (target == null || targetId.equals(admin.getUniqueId())) {
                    admin.sendMessage(ChatColor.RED + plugin.message("player-not-found", "Player not found!"));
                    openTeleportTargetMenu(admin, ownerId, bedUuid, holder.getContextPage(), holder.getPage());
                    return;
                }

                Runnable reopenActions = () -> openActionMenu(admin, ownerId, holder.getContextPage(), bedUuid);
                if (!teleportFromMenu(admin, target, owner, bedUuid, holder, reopenActions)) {
                    reopenActions.run();
                }
            }
        }
    }

    private static void handleGrantTargetMenuClick(Player admin, int slot, String rowId,
            AdminBedsMenuHolder holder) {
        UUID ownerId = holder.getOwnerId();
        String bedUuid = holder.getBedUuid();
        if (ownerId == null || bedUuid == null) {
            openOwnerMenu(admin, 0);
            return;
        }
        if (slot != PRIMARY_ACTION_SLOT && slot != CLOSE_SLOT
                && holder.transfersOwnership() != plugin.getConfig().getBoolean("exclusive-bed")) {
            sendGrantModeChanged(admin);
            openActionMenu(admin, ownerId, holder.getContextPage(), bedUuid);
            return;
        }

        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> openGrantTargetMenu(admin, ownerId, bedUuid, holder.getContextPage(),
                    holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT -> openActionMenu(admin, ownerId, holder.getContextPage(), bedUuid);
            case CLOSE_SLOT -> admin.closeInventory();
            case NEXT_PAGE_SLOT -> openGrantTargetMenu(admin, ownerId, bedUuid, holder.getContextPage(),
                    holder.getPage() + 1);
            default -> {
                UUID targetId = parseUuid(rowId);
                if (targetId == null) {
                    return;
                }

                OfflinePlayer owner = getOwner(ownerId);
                OfflinePlayer target = Bukkit.getOfflinePlayer(targetId);
                if (owner == null) {
                    openOwnerMenu(admin, 0);
                    return;
                }

                Runnable grant = () -> {
                    if (holder.transfersOwnership() != plugin.getConfig().getBoolean("exclusive-bed")) {
                        sendGrantModeChanged(admin);
                    } else if (grantRespawnPointToPlayer(admin, target, owner, bedUuid, holder.transfersOwnership())
                            && holder.transfersOwnership()) {
                        openOwnerBedsMenu(admin, ownerId, holder.getContextPage());
                        return;
                    }
                    openActionMenu(admin, ownerId, holder.getContextPage(), bedUuid);
                };
                if (!isKnownPlayer(target) || ownerId.equals(targetId)
                        || !waitForOwnerPoint(admin, owner, bedUuid, currentAdminSelection(admin, holder), grant)) {
                    grant.run();
                }
            }
        }
    }

    private static void renderOwnerMenu(Inventory inventory, List<OfflinePlayer> owners,
            Map<UUID, Integer> counts, int page, int totalPages) {
        inventory.clear();
        fillBottomRow(inventory);

        for (int slot = 0; slot < owners.size(); slot++) {
            OfflinePlayer owner = owners.get(slot);
            plugin.getMenuHeads().setHead(inventory, slot, owner.getUniqueId(),
                    createOwnerItem(owner, counts.getOrDefault(owner.getUniqueId(), 0)));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.GRAY + plugin.message("admin-beds-prompt", "Choose a player to manage."));
        if (owners.isEmpty()) {
            lore.add(ChatColor.RED + plugin.message("admin-beds-empty",
                    "No players have saved beds."));
        }
        inventory.setItem(INFO_SLOT, createControlItem(Material.PLAYER_HEAD,
                ChatColor.GOLD + plugin.message("admin-beds-page", "Players {1}/{2}")
                        .replace("{1}", Integer.toString(page + 1))
                        .replace("{2}", Integer.toString(totalPages)),
                lore));
        inventory.setItem(CLOSE_SLOT, createControlItem(Material.BARRIER,
                ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore", "Close the beds management menu."))));

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static void renderOwnerBedsMenu(Inventory inventory, OfflinePlayer owner, List<BedMenuEntry> entries, int page,
            int totalPages) {
        inventory.clear();
        fillBottomRow(inventory);

        for (int slot = 0; slot < entries.size(); slot++) {
            inventory.setItem(slot, createBedListItem(entries.get(slot)));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        inventory.setItem(INFO_SLOT, createControlItem(Material.BOOK,
                ChatColor.GOLD + plugin.message("admin-beds-owner-page", "{1}'s beds {2}/{3}")
                        .replace("{1}", formatOwnerNameInline(owner, ChatColor.GOLD))
                        .replace("{2}", Integer.toString(page + 1))
                        .replace("{3}", Integer.toString(totalPages)),
                List.of(
                        ChatColor.GRAY + plugin.message("admin-beds-owner-prompt",
                                "Click a bed to rename, remove, or teleport to it."),
                        formatOwnerLoreName(owner))));
        inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("admin-beds-back-players", "Back to players"),
                List.of(ChatColor.GRAY + plugin.message("admin-beds-back-players-lore",
                        "Return to the player selection menu."))));
        inventory.setItem(CLOSE_SLOT, createControlItem(Material.BARRIER,
                ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore", "Close the beds management menu."))));

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static void renderActionMenu(Inventory inventory, OfflinePlayer owner, BedMenuEntry entry) {
        fillInventory(inventory, Material.GRAY_STAINED_GLASS_PANE, ChatColor.DARK_GRAY + " ");

        inventory.setItem(ACTION_PREVIEW_SLOT, createBedPreviewItem(owner, entry));
        inventory.setItem(ACTION_RENAME_SLOT, createActionItem(Material.NAME_TAG, true,
                plugin.message("bed-action-rename", "Rename bed"),
                plugin.message("bed-action-rename-lore", "Rename this saved bed.")));
        inventory.setItem(ACTION_TELEPORT_SELF_SLOT, createActionItem(
                entry.canVerifyPoint() ? Material.ENDER_PEARL : Material.GRAY_DYE,
                entry.canVerifyPoint(),
                plugin.message("admin-beds-teleport-self", "Teleport to bed"),
                plugin.message("admin-beds-teleport-self-lore", "Teleport yourself to this saved bed.")));
        inventory.setItem(ACTION_TELEPORT_OTHER_SLOT, createActionItem(
                entry.canVerifyPoint() ? Material.PLAYER_HEAD : Material.GRAY_DYE,
                entry.canVerifyPoint(),
                plugin.message("admin-beds-teleport-other", "Teleport player to bed"),
                plugin.message("admin-beds-teleport-other-lore", "Choose another player to teleport to this bed.")));
        inventory.setItem(ACTION_GRANT_SLOT, createActionItem(
                entry.canVerifyPoint() ? Material.CHEST : Material.GRAY_DYE,
                entry.canVerifyPoint(),
                plugin.message("admin-beds-give", "Give point"),
                plugin.message("admin-beds-give-lore", "Choose a player to receive this respawn point.")));
        inventory.setItem(ACTION_REMOVE_SLOT, createActionItem(Material.BARRIER, true,
                plugin.message("bed-action-remove", "Remove bed"),
                plugin.message("bed-action-remove-lore", "Remove this bed from the saved list.")));
        inventory.setItem(ACTION_BACK_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to beds"), List.of()));
    }

    private static void renderTeleportTargetMenu(Inventory inventory, OfflinePlayer owner, BedMenuEntry entry,
            List<Player> targets, int page, int totalPages) {
        inventory.clear();
        fillBottomRow(inventory);

        int startIndex = page * PAGE_SIZE;
        int endIndex = Math.min(startIndex + PAGE_SIZE, targets.size());
        for (int slot = 0; slot + startIndex < endIndex; slot++) {
            var target = targets.get(startIndex + slot);
            plugin.getMenuHeads().setHead(inventory, slot, target.getUniqueId(), createTeleportTargetItem(target));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.GRAY + plugin.message("admin-beds-target-prompt",
                "Choose a player to teleport to this bed."));
        lore.add(formatOwnerBedLabel(owner, entry));
        if (targets.isEmpty()) {
            lore.add(ChatColor.RED + plugin.message("admin-beds-target-empty",
                    "No other online players are available."));
        }
        inventory.setItem(INFO_SLOT, createControlItem(Material.PLAYER_HEAD,
                ChatColor.GOLD + plugin.message("admin-beds-target-page", "Teleport targets {1}/{2}")
                        .replace("{1}", Integer.toString(page + 1))
                        .replace("{2}", Integer.toString(totalPages)),
                lore));
        inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to beds"),
                List.of(ChatColor.GRAY + plugin.message("admin-beds-target-back-lore",
                        "Return to the selected bed actions."))));
        inventory.setItem(CLOSE_SLOT, createControlItem(Material.BARRIER,
                ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore", "Close the beds management menu."))));

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static void renderGrantTargetMenu(Inventory inventory, OfflinePlayer owner, BedMenuEntry entry,
            List<OfflinePlayer> targets, int page, int totalPages, boolean transferOwnership) {
        inventory.clear();
        fillBottomRow(inventory);

        int startIndex = page * PAGE_SIZE;
        int endIndex = Math.min(startIndex + PAGE_SIZE, targets.size());
        for (int slot = 0; slot + startIndex < endIndex; slot++) {
            var target = targets.get(startIndex + slot);
            plugin.getMenuHeads().setHead(inventory, slot, target.getUniqueId(), createGrantTargetItem(target));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.GRAY + plugin.message("admin-beds-give-prompt",
                "Choose a player to receive this respawn point."));
        lore.add(ChatColor.GRAY + (transferOwnership
                ? plugin.message("admin-beds-grant-transfer", "The recipient takes over ownership.")
                : plugin.message("admin-beds-grant-copy", "The current owner keeps their saved point.")));
        lore.add(formatOwnerBedLabel(owner, entry));
        if (targets.isEmpty()) {
            lore.add(ChatColor.RED + plugin.message("admin-beds-give-empty",
                    "No known players can receive this respawn point."));
        }
        inventory.setItem(INFO_SLOT, createControlItem(Material.CHEST,
                ChatColor.GOLD + plugin.message("admin-beds-give-page", "Recipients {1}/{2}")
                        .replace("{1}", Integer.toString(page + 1))
                        .replace("{2}", Integer.toString(totalPages)),
                lore));
        inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to beds"),
                List.of(ChatColor.GRAY + plugin.message("admin-beds-give-back-lore",
                        "Return to the selected respawn point actions."))));
        inventory.setItem(CLOSE_SLOT, createControlItem(Material.BARRIER,
                ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore", "Close the beds management menu."))));

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static ItemStack createOwnerItem(OfflinePlayer owner, int count) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        MenuItems.setName(meta, (owner.isOnline() ? ChatColor.GREEN : ChatColor.RED)
                + PlayerUtils.getOfflinePlayerName(owner));
        MenuItems.setLore(meta, List.of(
                ChatColor.GRAY + plugin.message("admin-beds-owner-count", "Beds saved: {1}")
                        .replace("{1}", Integer.toString(count)),
                ChatColor.YELLOW + plugin.message("admin-beds-owner-click",
                        "Click to manage this player's beds.")));
        meta.getPersistentDataContainer().set(PluginKeys.adminOwner(), PersistentDataType.STRING,
                owner.getUniqueId().toString());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createBedListItem(BedMenuEntry entry) {
        ItemStack item = new ItemStack(entry.displayMaterial(), entry.displayAmount());
        ItemMeta meta = item.getItemMeta();
        MenuItems.setName(meta, switch (entry.status()) {
            case AVAILABLE -> ChatColor.GREEN + entry.displayName();
            case UNLOADED -> ChatColor.WHITE + entry.displayName();
            case COOLDOWN, DEPLETED, DISABLED, MISSING, UNVERIFIABLE, OBSTRUCTED -> ChatColor.RED + entry.displayName();
        });
        MenuItems.setLore(meta, buildBedLore(entry));
        meta.getPersistentDataContainer().set(PluginKeys.adminBed(), PersistentDataType.STRING, entry.uuid());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createBedPreviewItem(OfflinePlayer owner, BedMenuEntry entry) {
        ItemStack item = new ItemStack(entry.displayMaterial(), entry.displayAmount());
        ItemMeta meta = item.getItemMeta();
        MenuItems.setName(meta, ChatColor.YELLOW + entry.displayName());

        List<String> lore = new ArrayList<>();
        lore.add(formatOwnerLoreName(owner));
        RespawnPointMenuLore.appendMetadataLore(lore, plugin, entry, false);
        lore.add("");
        switch (entry.status()) {
            case AVAILABLE -> lore.add(ChatColor.GREEN + plugin.message("bed-action-ready", "Ready to manage."));
            case DEPLETED -> lore.add(ChatColor.RED + plugin.message("respawn-anchor-depleted",
                    "This respawn anchor has no charges."));
            case UNLOADED -> lore.add(ChatColor.GRAY + plugin.message("respawn-menu-point-retry",
                    "Area unloaded. Select to retry the check."));
            case MISSING, UNVERIFIABLE -> lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
        }
        MenuItems.setLore(meta, lore);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createTeleportTargetItem(Player target) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        MenuItems.setName(meta, ChatColor.GREEN + target.getName());
        MenuItems.setLore(meta, List.of(ChatColor.GRAY + plugin.message("admin-beds-target-click",
                "Click to teleport this player to the bed.")));
        meta.getPersistentDataContainer().set(PluginKeys.adminTarget(), PersistentDataType.STRING,
                target.getUniqueId().toString());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createGrantTargetItem(OfflinePlayer target) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        MenuItems.setName(meta, (target.isOnline() ? ChatColor.GREEN : ChatColor.RED)
                + PlayerUtils.getOfflinePlayerName(target));
        MenuItems.setLore(meta, List.of(ChatColor.GRAY + plugin.message("admin-beds-give-target-click",
                "Click to give this respawn point to the player.")));
        meta.getPersistentDataContainer().set(PluginKeys.adminTarget(), PersistentDataType.STRING,
                target.getUniqueId().toString());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static boolean teleportFromMenu(Player admin, Player target, OfflinePlayer owner, String bedUuid,
            AdminBedsMenuHolder holder, Runnable onSuccess) {
        boolean bedrock = plugin.getBedrockMenus().isCurrentResponse(admin, holder);
        BooleanSupplier currentSelection = currentAdminSelection(admin, holder);
        Runnable returnToMenu = () -> {
            if (currentSelection.getAsBoolean() && (!bedrock || target != admin)) {
                onSuccess.run();
            }
        };
        Runnable retry = () -> {
            if (!teleportPlayerToBed(admin, target, owner, bedUuid, returnToMenu)) {
                int page = holder.getViewType() == AdminBedsMenuHolder.ViewType.ACTIONS
                        ? holder.getPage() : holder.getContextPage();
                openActionMenu(admin, owner.getUniqueId(), page, bedUuid);
            }
        };
        return (target.isConnected() && waitForOwnerPoint(admin, owner, bedUuid, currentSelection, retry))
                || teleportPlayerToBed(admin, target, owner, bedUuid, returnToMenu);
    }

    private static BooleanSupplier currentAdminSelection(Player admin, AdminBedsMenuHolder holder) {
        var menus = plugin.getBedrockMenus();
        boolean bedrock = menus.isCurrentResponse(admin, holder);
        InventoryView javaView = bedrock ? null : admin.getOpenInventory();
        long selection = holder.markTeleportSelection();
        return () -> holder.isCurrentTeleportSelection(selection)
                && (bedrock ? menus.isCurrentResponse(admin, holder)
                        : admin.getOpenInventory() == javaView && javaView.getTopInventory().getHolder(false) == holder)
                && canUseAdminView(admin, holder);
    }

    private static boolean waitForOwnerPoint(Player admin, OfflinePlayer owner, String bedUuid,
            BooleanSupplier currentSelection, Runnable retry) {
        if (!admin.isConnected() || !plugin.hasAdminPermission(admin)) {
            return false;
        }
        try {
            BedData point = plugin.getPlayerBedStore().readOwnedPoint(owner.getUniqueId(), bedUuid);
            return point != null && waitForPointPresence(point, currentSelection, retry);
        } catch (SQLException exception) {
            // The action's final read reports storage failures through the usual path.
            return false;
        }
    }

    private static boolean teleportPlayerToBed(Player admin, Player target, OfflinePlayer owner, String bedUuid,
            Runnable onSuccess) {
        if (!admin.isConnected() || !plugin.hasAdminPermission(admin)) {
            sendPermissionDenied(admin);
            return false;
        }
        BedData point;
        try {
            point = plugin.getPlayerBedStore().readOwnedPoint(owner.getUniqueId(), bedUuid);
        } catch (SQLException exception) {
            sendStorageFailure(admin, exception);
            return false;
        }
        if (point == null) {
            return sendGrantSourceMissing(admin);
        }
        BedStatus status = resolveStatus(inspectLoadedRespawnPoint(point, bedUuid));
        if (!status.isPointVerified()) {
            admin.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
            return false;
        }
        Location teleportLocation = point.getSpawnLocation();
        if (teleportLocation == null || !teleportLocation.isWorldLoaded()) {
            admin.sendMessage(ChatColor.RED + BedStatus.UNVERIFIABLE.pointUnavailableMessage(plugin));
            return false;
        }

        String ownerName = PlayerUtils.getOfflinePlayerName(owner);
        if (!target.isConnected()) {
            admin.sendMessage(ChatColor.RED + plugin.message("player-not-found", "Player not found!"));
            return false;
        }

        boolean bypassedWorldPolicy = !plugin.isWorldEnabled(teleportLocation.getWorld().getName());
        boolean started = TeleportUtils.teleport(target, () -> teleportLocation, outcome -> {
            if (outcome != Outcome.ARRIVED) {
                if (admin.isConnected()) {
                    if (outcome == Outcome.NO_RESPONSE) {
                        sendAdminTeleportPending(admin);
                        return;
                    }
                    admin.sendMessage(ChatColor.RED + plugin.message("admin-beds-teleport-failed",
                            "Could not teleport the player to that bed."));
                }
                return;
            }

            AuditLog.logAdminTeleport(admin, owner, target, bedUuid, point, bypassedWorldPolicy);
            boolean self = target.getUniqueId().equals(admin.getUniqueId());
            if (admin.isConnected()) {
                if (self) {
                    admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-self-success",
                            "Teleported to {1}'s bed.").replace("{1}", ownerName));
                } else {
                    admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-other-success",
                            "Teleported {1} to {2}'s bed.")
                            .replace("{1}", target.getName())
                            .replace("{2}", ownerName));
                }
            }
            if (!self && target.isConnected()) {
                target.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-target-message",
                        "An admin teleported you to {1}'s bed.").replace("{1}", ownerName));
            }
            if (admin.isConnected()) {
                onSuccess.run();
            }
        });
        if (!started) {
            sendAdminTeleportPending(admin);
        }
        return started;
    }

    private static void sendAdminTeleportPending(Player admin) {
        admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-pending",
                "The player's teleport is still pending. Wait for the result or have them rejoin."));
    }

    private static boolean grantRespawnPointToPlayer(Player admin, OfflinePlayer target, OfflinePlayer owner,
            String bedUuid, boolean transferOwnership) {
        if (!admin.isConnected() || !plugin.hasAdminPermission(admin)) {
            sendPermissionDenied(admin);
            return false;
        }
        if (owner.getUniqueId().equals(target.getUniqueId()) || !isKnownPlayer(target)) {
            admin.sendMessage(ChatColor.RED + plugin.message("player-not-found", "Player not found!"));
            return false;
        }
        String ownerName = PlayerUtils.getOfflinePlayerName(owner);
        String targetName = PlayerUtils.getOfflinePlayerName(target);
        var store = plugin.getPlayerBedStore();
        if (store.importLegacyBeds(target).failed()) {
            sendLegacyImportFailure(admin);
            return false;
        }
        OwnershipChange change;
        try {
            BedData point = store.readOwnedPoint(owner.getUniqueId(), bedUuid);
            if (point == null) {
                return sendGrantSourceMissing(admin);
            }
            // Verify the selected point before entering the ownership transaction, which rechecks its loaded UUID.
            BedStatus status = resolveStatus(inspectLoadedRespawnPoint(point, bedUuid));
            if (!status.isPointVerified()) {
                admin.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
                return false;
            }
            change = store.grantRespawnPoint(owner.getUniqueId(), target.getUniqueId(), bedUuid, transferOwnership);
        } catch (SQLException exception) {
            sendStorageFailure(admin, exception);
            return false;
        }

        if (change.status() == OwnershipStatus.ALREADY_OWNED) {
            admin.sendMessage(ChatColor.RED + plugin.message("admin-beds-give-already-has",
                    "{1} already has this respawn point.").replace("{1}", targetName));
            return false;
        }

        if (change.status() == OwnershipStatus.POINT_MISSING || change.status() == OwnershipStatus.POINT_UNVERIFIABLE) {
            BedStatus status = change.status() == OwnershipStatus.POINT_MISSING ? BedStatus.MISSING : BedStatus.UNVERIFIABLE;
            admin.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
            return false;
        }
        if (change.status() == OwnershipStatus.POLICY_CHANGED) {
            sendGrantModeChanged(admin);
            return false;
        }
        if (change.status() != OwnershipStatus.COMMITTED) {
            return sendGrantSourceMissing(admin);
        }

        AuditLog.logAdminGrant(admin, owner, target, bedUuid, change.point(), transferOwnership);
        admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-give-success",
                "Gave {1}'s respawn point to {2}.")
                .replace("{1}", ownerName)
                .replace("{2}", targetName));

        String targetMessage = ChatColor.YELLOW + plugin.message("admin-beds-give-received",
                "An admin gave you {1}'s respawn point.").replace("{1}", ownerName);
        Player onlineTarget = target.getPlayer();
        if (onlineTarget != null && onlineTarget.isOnline()) {
            onlineTarget.sendMessage(targetMessage);
        } else {
            plugin.getPlayerBedStore().queuePendingMessage(target.getUniqueId(), targetMessage);
        }
        return true;
    }

    private static boolean sendGrantSourceMissing(Player admin) {
        admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                "That player no longer has that bed saved."));
        return false;
    }

    private static void sendGrantModeChanged(Player admin) {
        admin.sendMessage(ChatColor.RED + plugin.message("admin-beds-grant-mode-changed",
                "Ownership settings have changed. Choose the grant again under the current settings."));
    }

    private static OfflinePlayer getOwner(UUID ownerId) {
        return ownerId == null ? null : Bukkit.getOfflinePlayer(ownerId);
    }

    private static PlayerBedsData getPlayerBedsData(OfflinePlayer owner) {
        return loadPlayerBedsData(owner);
    }

    private static List<OfflinePlayer> getOwnerCandidates() throws SQLException {
        List<OfflinePlayer> owners = new ArrayList<>();
        for (UUID ownerId : plugin.getPlayerBedStore().getPlayersWithBeds()) {
            owners.add(Bukkit.getOfflinePlayer(ownerId));
        }
        owners.sort(PlayerUtils.offlinePlayerListComparator());
        return owners;
    }

    private static List<Player> getTeleportTargets(Player admin) {
        List<Player> targets = new ArrayList<>();
        Bukkit.getOnlinePlayers().forEach(player -> {
            if (!player.getUniqueId().equals(admin.getUniqueId())) {
                targets.add(player);
            }
        });
        targets.sort(onlinePlayerListComparator());
        return targets;
    }

    private static Comparator<Player> onlinePlayerListComparator() {
        return Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(player -> player.getUniqueId().toString());
    }

    private static OwnerBedPage getOwnerBedPage(OfflinePlayer owner, int requestedPage) {
        List<Map.Entry<String, BedData>> points = sortOwnerPoints(getPlayerBedsData(owner));
        int totalPages = Math.max(1, Math.ceilDiv(points.size(), PAGE_SIZE));
        int page = Math.clamp(requestedPage, 0, totalPages - 1);
        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, points.size());
        List<BedMenuEntry> entries = new ArrayList<>(end - start);
        for (int index = start; index < end; index++) {
            entries.add(createOwnerBedEntry(points.get(index), index + 1));
        }
        return new OwnerBedPage(page, totalPages, entries);
    }

    private record OwnerBedPage(int page, int totalPages, List<BedMenuEntry> entries) {
    }

    private static List<Map.Entry<String, BedData>> sortOwnerPoints(PlayerBedsData data) {
        if (data == null || data.getPlayerBedData() == null) {
            return List.of();
        }

        List<Map.Entry<String, BedData>> points = new ArrayList<>(data.getPlayerBedData().entrySet());
        points.sort(Comparator.comparing((Map.Entry<String, BedData> point) -> point.getValue().getSortKey(),
                String.CASE_INSENSITIVE_ORDER).thenComparing(Map.Entry::getKey));
        return points;
    }

    private static BedMenuEntry getOwnerBedEntry(OfflinePlayer owner, String bedUuid) {
        var store = plugin.getPlayerBedStore();
        store.importLegacyBeds(owner);
        try {
            BedData point = store.readOwnedPoint(owner.getUniqueId(), bedUuid);
            if (point == null) {
                return null;
            }
            if (point.hasCustomName()) {
                return createOwnerBedEntry(Map.entry(bedUuid, point), 1);
            }
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.FINE, "Could not read staff respawn point " + bedUuid, exception);
            return null;
        }
        // Default names use the same position as the owner list.
        List<Map.Entry<String, BedData>> points = sortOwnerPoints(loadPlayerBedsData(owner.getUniqueId()));
        for (int index = 0; index < points.size(); index++) {
            var point = points.get(index);
            if (point.getKey().equalsIgnoreCase(bedUuid)) {
                return createOwnerBedEntry(point, index + 1);
            }
        }
        return null;
    }

    private static BedMenuEntry createOwnerBedEntry(Map.Entry<String, BedData> point, int index) {
        var inspection = inspectLoadedRespawnPoint(point.getValue(), point.getKey());
        var data = inspection.blockData();
        return BedMenuEntry.create(plugin, point.getKey(), point.getValue(), index, resolveStatus(inspection), 0L,
                data, BedMenuEntry.observeStrawUses(plugin, point.getKey(), point.getValue(),
                        data == null ? null : data.getMaterial()));
    }

    private static BedStatus resolveStatus(PointInspection inspection) {
        if (inspection.presence() == Presence.UNVERIFIABLE) {
            return inspection.chunkUnloaded() ? BedStatus.UNLOADED : BedStatus.UNVERIFIABLE;
        }
        if (inspection.presence() == Presence.ABSENT) {
            return BedStatus.MISSING;
        }
        if (inspection.blockData() instanceof RespawnAnchor anchor && anchor.getCharges() == 0) {
            return BedStatus.DEPLETED;
        }
        return BedStatus.AVAILABLE;
    }

    private static List<String> buildBedLore(BedMenuEntry entry) {
        List<String> lore = new ArrayList<>();
        boolean hasMetadata = RespawnPointMenuLore.appendMetadataLore(lore, plugin, entry, false);
        if (hasMetadata) {
            lore.add("");
        }
        switch (entry.status()) {
            case AVAILABLE -> lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage",
                    "Click to manage this bed."));
            case DEPLETED -> {
                lore.add(ChatColor.RED + plugin.message("respawn-anchor-depleted",
                        "This respawn anchor has no charges."));
                lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
            }
            case UNLOADED -> lore.add(ChatColor.GRAY + plugin.message("respawn-menu-point-retry",
                    "Area unloaded. Select to retry the check."));
            case MISSING, UNVERIFIABLE -> lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
        }
        return lore;
    }

    private static String formatOwnerNameInline(OfflinePlayer owner, ChatColor surroundingColor) {
        String ownerName = PlayerUtils.getOfflinePlayerName(owner);
        if (owner != null && !owner.isOnline()) {
            return ChatColor.RED + ownerName + surroundingColor;
        }

        return ownerName;
    }

    private static String formatOwnerLoreName(OfflinePlayer owner) {
        return (owner != null && !owner.isOnline() ? ChatColor.RED : ChatColor.DARK_PURPLE)
                + PlayerUtils.getOfflinePlayerName(owner);
    }

    private static String formatOwnerBedLabel(OfflinePlayer owner, BedMenuEntry entry) {
        return formatOwnerLoreName(owner) + ChatColor.GRAY + ": " + ChatColor.YELLOW + entry.displayName();
    }

    private static String formatActionMenuTitle(BedMenuEntry entry) {
        String title = plugin.message("admin-beds-actions-title", "Admin: {1}");
        if (title.contains("{1}")) {
            return title.replace("{1}", entry.displayName());
        }

        return title + ": " + entry.displayName();
    }

    private static UUID parseUuid(String value) {
        if (value == null) {
            return null;
        }

        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

}
