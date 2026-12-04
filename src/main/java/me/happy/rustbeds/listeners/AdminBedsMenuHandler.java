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
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static me.happy.rustbeds.gui.MenuItems.createActionItem;
import static me.happy.rustbeds.gui.MenuItems.createControlItem;
import static me.happy.rustbeds.gui.MenuItems.fillBottomRow;
import static me.happy.rustbeds.gui.MenuItems.fillInventory;
import static me.happy.rustbeds.utils.BedsUtils.inspectLoadedRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.inspectRespawnPoint;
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
    private final JavaMenuClicks javaClicks = new JavaMenuClicks();

    public AdminBedsMenuHandler(RustBeds plugin) {
        AdminBedsMenuHandler.plugin = plugin;
    }

    public static void openOwnerMenu(Player admin, int requestedPage) {
        if (!canOpenAdminMenu(admin)) {
            return;
        }

        List<OfflinePlayer> owners;
        try {
            owners = getOwnerCandidates();
        } catch (SQLException exception) {
            sendStorageFailure(admin, exception);
            return;
        }
        int totalPages = Math.max(1, (int) Math.ceil(owners.size() / (double) PAGE_SIZE));
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(),
                AdminBedsMenuHolder.ViewType.OWNER_LIST, page, 0, null, null);
        String title = plugin.message("admin-beds-title", "Admin beds");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderOwnerMenu(inventory, owners, page, totalPages);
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

        List<BedMenuEntry> entries = getOwnerBedEntries(owner, !plugin.getBedrockMenus().isBedrockPlayer(admin));
        if (entries.isEmpty()) {
            admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-owner-no-beds",
                    "That player has no saved beds."));
            openOwnerMenu(admin, 0);
            return;
        }

        int totalPages = Math.max(1, (int) Math.ceil(entries.size() / (double) PAGE_SIZE));
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        AdminBedsMenuHolder holder = new AdminBedsMenuHolder(admin.getUniqueId(), AdminBedsMenuHolder.ViewType.BED_LIST,
                page, 0, ownerId, null);
        String title = plugin.message("admin-beds-owner-title", "Player beds");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderOwnerBedsMenu(inventory, owner, entries, page, totalPages);
        int startIndex = page * PAGE_SIZE;
        int pointCount = Math.min(PAGE_SIZE, entries.size() - startIndex);
        presentMenu(admin, holder, title, INFO_SLOT,
                slot -> slot < pointCount ? entries.get(startIndex + slot) : null,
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

        BedMenuEntry entry = getOwnerBedEntry(admin, owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, returnPage);
            return;
        }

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

        BedMenuEntry entry = getOwnerBedEntry(admin, owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, returnPage);
            return;
        }

        if (!entry.status().isPointVerified()) {
            admin.sendMessage(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
            openActionMenu(admin, ownerId, returnPage, bedUuid);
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

        BedMenuEntry entry = getOwnerBedEntry(admin, owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, returnPage);
            return;
        }

        if (!entry.status().isPointVerified()) {
            admin.sendMessage(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
            openActionMenu(admin, ownerId, returnPage, bedUuid);
            return;
        }

        List<OfflinePlayer> targets;
        try {
            targets = getGrantTargets(ownerId, bedUuid);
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

        if (slot == PREVIOUS_PAGE_SLOT || slot == NEXT_PAGE_SLOT || slot == PRIMARY_ACTION_SLOT || slot == CLOSE_SLOT) {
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
        if (!holder.isValid() || !holder.getViewerId().equals(admin.getUniqueId())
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
            case PRIMARY_ACTION_SLOT, CLOSE_SLOT -> admin.closeInventory();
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
            if (!teleportPlayerToBed(admin, admin, owner, bedUuid, admin::closeInventory)) {
                openActionMenu(admin, ownerId, holder.getPage(), bedUuid);
            }
            return;
        }

        BedMenuEntry entry = getOwnerBedEntry(admin, owner, bedUuid);
        if (entry == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            openOwnerBedsMenu(admin, ownerId, holder.getPage());
            return;
        }

        switch (slot) {
            case ACTION_BACK_SLOT -> openOwnerBedsMenu(admin, ownerId, holder.getPage());
            case ACTION_RENAME_SLOT -> {
                if (!entry.status().isPointVerified()) {
                    return;
                }

                BedMenuInputListener.beginRenamePrompt(admin, ownerId, bedUuid, holder.getPage(),
                        entry.displayName());
            }
            case ACTION_TELEPORT_OTHER_SLOT -> {
                if (!entry.status().isPointVerified()) {
                    admin.sendMessage(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
                    openActionMenu(admin, ownerId, holder.getPage(), bedUuid);
                    return;
                }

                openTeleportTargetMenu(admin, ownerId, bedUuid, holder.getPage(), 0);
            }
            case ACTION_GRANT_SLOT -> {
                if (!entry.status().isPointVerified()) {
                    admin.sendMessage(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
                    openActionMenu(admin, ownerId, holder.getPage(), bedUuid);
                    return;
                }

                openGrantTargetMenu(admin, ownerId, bedUuid, holder.getPage(), 0);
            }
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
                if (!teleportPlayerToBed(admin, target, owner, bedUuid, reopenActions)) {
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

                if (grantRespawnPointToPlayer(admin, target, owner, bedUuid, holder.transfersOwnership())
                        && holder.transfersOwnership()) {
                    openOwnerBedsMenu(admin, ownerId, holder.getContextPage());
                } else {
                    openActionMenu(admin, ownerId, holder.getContextPage(), bedUuid);
                }
            }
        }
    }

    private static void renderOwnerMenu(Inventory inventory, List<OfflinePlayer> owners, int page, int totalPages) {
        inventory.clear();
        fillBottomRow(inventory);

        int startIndex = page * PAGE_SIZE;
        int endIndex = Math.min(startIndex + PAGE_SIZE, owners.size());
        for (int slot = 0; slot + startIndex < endIndex; slot++) {
            inventory.setItem(slot, createOwnerItem(owners.get(startIndex + slot)));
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
        inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.BARRIER,
                ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore", "Close the beds management menu."))));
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

        int startIndex = page * PAGE_SIZE;
        int endIndex = Math.min(startIndex + PAGE_SIZE, entries.size());
        for (int slot = 0; slot + startIndex < endIndex; slot++) {
            inventory.setItem(slot, createBedListItem(entries.get(startIndex + slot)));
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
        inventory.setItem(ACTION_RENAME_SLOT, createActionItem(
                entry.status().isPointVerified() ? Material.NAME_TAG : Material.GRAY_DYE,
                entry.status().isPointVerified(),
                plugin.message("bed-action-rename", "Rename bed"),
                plugin.message("bed-action-rename-lore", "Rename this saved bed.")));
        inventory.setItem(ACTION_TELEPORT_SELF_SLOT, createActionItem(
                entry.status().isPointVerified() ? Material.ENDER_PEARL : Material.GRAY_DYE,
                entry.status().isPointVerified(),
                plugin.message("admin-beds-teleport-self", "Teleport to bed"),
                plugin.message("admin-beds-teleport-self-lore", "Teleport yourself to this saved bed.")));
        inventory.setItem(ACTION_TELEPORT_OTHER_SLOT, createActionItem(
                entry.status().isPointVerified() ? Material.PLAYER_HEAD : Material.GRAY_DYE,
                entry.status().isPointVerified(),
                plugin.message("admin-beds-teleport-other", "Teleport player to bed"),
                plugin.message("admin-beds-teleport-other-lore", "Choose another player to teleport to this bed.")));
        inventory.setItem(ACTION_GRANT_SLOT, createActionItem(
                entry.status().isPointVerified() ? Material.CHEST : Material.GRAY_DYE,
                entry.status().isPointVerified(),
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
            inventory.setItem(slot, createTeleportTargetItem(targets.get(startIndex + slot)));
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
            inventory.setItem(slot, createGrantTargetItem(targets.get(startIndex + slot)));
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

    private static ItemStack createOwnerItem(OfflinePlayer owner) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        meta.setOwningPlayer(owner);
        MenuItems.setName(meta, (owner.isOnline() ? ChatColor.GREEN : ChatColor.RED)
                + PlayerUtils.getOfflinePlayerName(owner));
        MenuItems.setLore(meta, List.of(
                ChatColor.GRAY + plugin.message("admin-beds-owner-count", "Beds saved: {1}")
                        .replace("{1}", Integer.toString(getSavedBedCount(owner))),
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
            case MISSING, UNVERIFIABLE -> lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
        }
        MenuItems.setLore(meta, lore);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createTeleportTargetItem(Player target) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        meta.setOwningPlayer(target);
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
        meta.setOwningPlayer(target);
        MenuItems.setName(meta, (target.isOnline() ? ChatColor.GREEN : ChatColor.RED)
                + PlayerUtils.getOfflinePlayerName(target));
        MenuItems.setLore(meta, List.of(ChatColor.GRAY + plugin.message("admin-beds-give-target-click",
                "Click to give this respawn point to the player.")));
        meta.getPersistentDataContainer().set(PluginKeys.adminTarget(), PersistentDataType.STRING,
                target.getUniqueId().toString());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static boolean teleportPlayerToBed(Player admin, Player target, OfflinePlayer owner, String bedUuid,
            Runnable onSuccess) {
        if (!plugin.hasAdminPermission(admin)) {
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
        BedStatus status = resolveStatus(inspectRespawnPoint(point, bedUuid));
        if (!status.isPointVerified()) {
            admin.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
            return false;
        }
        Location teleportLocation = getSpawnLocation(point);
        if (teleportLocation == null || !teleportLocation.isWorldLoaded()) {
            admin.sendMessage(ChatColor.RED + BedStatus.UNVERIFIABLE.pointUnavailableMessage(plugin));
            return false;
        }

        String ownerName = PlayerUtils.getOfflinePlayerName(owner);
        if (!target.isOnline() || !target.isConnected()) {
            admin.sendMessage(ChatColor.RED + plugin.message("player-not-found", "Player not found!"));
            return false;
        }

        boolean bypassedWorldPolicy = !plugin.isWorldEnabled(teleportLocation.getWorld().getName());
        Inventory originalMenu = admin.getOpenInventory().getTopInventory();
        TeleportUtils.teleport(target, teleportLocation).thenAccept(arrived -> {
            if (!arrived) {
                if (admin.isOnline()) {
                    admin.sendMessage(ChatColor.RED + plugin.message("admin-beds-teleport-failed",
                            "Could not teleport the player to that bed."));
                }
                return;
            }

            AuditLog.logAdminTeleport(admin, owner, target, bedUuid, point, bypassedWorldPolicy);
            boolean self = target.getUniqueId().equals(admin.getUniqueId());
            if (admin.isOnline()) {
                if (self) {
                    admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-self-success",
                            "Teleported to {1}'s bed.").replace("{1}", ownerName));
                } else {
                    admin.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-other-success",
                            "Teleported {1} to {2}'s bed.")
                            .replace("{1}", target.getName())
                            .replace("{2}", ownerName));
                }
                if (originalMenu.equals(admin.getOpenInventory().getTopInventory())) {
                    onSuccess.run();
                }
            }
            if (!self && target.isOnline()) {
                target.sendMessage(ChatColor.YELLOW + plugin.message("admin-beds-teleport-target-message",
                        "An admin teleported you to {1}'s bed.").replace("{1}", ownerName));
            }
        });
        return true;
    }

    private static boolean grantRespawnPointToPlayer(Player admin, OfflinePlayer target, OfflinePlayer owner,
            String bedUuid, boolean transferOwnership) {
        if (!plugin.hasAdminPermission(admin)) {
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
            BedStatus status = resolveStatus(inspectRespawnPoint(point, bedUuid));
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

    private static int getSavedBedCount(OfflinePlayer owner) {
        PlayerBedsData playerBedsData = getPlayerBedsData(owner);
        if (playerBedsData == null || playerBedsData.getPlayerBedData() == null) {
            return 0;
        }
        return playerBedsData.getPlayerBedData().size();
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

    private static List<OfflinePlayer> getGrantTargets(UUID ownerId, String bedUuid) throws SQLException {
        Map<UUID, OfflinePlayer> knownPlayers = new HashMap<>();
        Bukkit.getOnlinePlayers().forEach(player -> knownPlayers.put(player.getUniqueId(), player));
        for (OfflinePlayer player : Bukkit.getOfflinePlayers()) {
            if (player != null) {
                knownPlayers.put(player.getUniqueId(), player);
            }
        }

        Set<UUID> existingOwners = plugin.getPlayerBedStore().getOwners(bedUuid);
        List<OfflinePlayer> targets = new ArrayList<>();
        for (OfflinePlayer player : knownPlayers.values()) {
            if (player == null || player.getUniqueId().equals(ownerId) || existingOwners.contains(player.getUniqueId())) {
                continue;
            }

            targets.add(player);
        }
        targets.sort(PlayerUtils.offlinePlayerListComparator());
        return targets;
    }

    private static Comparator<Player> onlinePlayerListComparator() {
        return Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(player -> player.getUniqueId().toString());
    }

    private static List<BedMenuEntry> getOwnerBedEntries(OfflinePlayer owner, boolean loadChunks) {
        PlayerBedsData playerBedsData = getPlayerBedsData(owner);
        if (playerBedsData == null || playerBedsData.getPlayerBedData() == null) {
            return List.of();
        }

        HashMap<String, BedData> savedBeds = playerBedsData.getPlayerBedData();
        if (savedBeds.isEmpty()) {
            return List.of();
        }

        List<Map.Entry<String, BedData>> sortedBeds = new ArrayList<>(savedBeds.entrySet());
        sortedBeds.sort(Comparator.comparing(entry -> entry.getValue().getSortKey(), String.CASE_INSENSITIVE_ORDER));

        List<BedMenuEntry> entries = new ArrayList<>();
        int index = 1;
        for (Map.Entry<String, BedData> entry : sortedBeds) {
            BedData bedData = entry.getValue();
            var inspection = loadChunks ? inspectRespawnPoint(bedData, entry.getKey())
                    : inspectLoadedRespawnPoint(bedData, entry.getKey());
            entries.add(BedMenuEntry.create(plugin, entry.getKey(), bedData, index, resolveStatus(inspection), 0L,
                    inspection.blockData()));
            index++;
        }
        return entries;
    }

    private static BedMenuEntry getOwnerBedEntry(Player admin, OfflinePlayer owner, String bedUuid) {
        for (BedMenuEntry entry : getOwnerBedEntries(owner, !plugin.getBedrockMenus().isBedrockPlayer(admin))) {
            if (entry.uuid().equalsIgnoreCase(bedUuid)) {
                return entry;
            }
        }
        return null;
    }

    private static BedStatus resolveStatus(PointInspection inspection) {
        if (inspection.presence() == Presence.UNVERIFIABLE) {
            return BedStatus.UNVERIFIABLE;
        }
        if (inspection.presence() == Presence.ABSENT) {
            return BedStatus.MISSING;
        }
        if (inspection.blockData() instanceof RespawnAnchor anchor && anchor.getCharges() == 0) {
            return BedStatus.DEPLETED;
        }
        return BedStatus.AVAILABLE;
    }

    private static Location getSpawnLocation(BedData bedData) {
        return bedData.getSpawnLocation();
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
