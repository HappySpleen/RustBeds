package me.happy.rustbeds.listeners;

import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.gui.BedMenuEntry;
import me.happy.rustbeds.gui.BedStatus;
import me.happy.rustbeds.gui.BedrockMenus.Delivery;
import me.happy.rustbeds.gui.RespawnMenuHolder;
import me.happy.rustbeds.gui.RespawnPointMenuLore;
import me.happy.rustbeds.gui.MenuItems;
import me.happy.rustbeds.listeners.JavaMenuClicks.Selection;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.models.ShareInvite;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.BedsUtils.Presence;
import me.happy.rustbeds.utils.PendingSpawn;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipChange;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipStatus;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.PluginKeys;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.logging.Level;

import static me.happy.rustbeds.gui.MenuItems.createActionItem;
import static me.happy.rustbeds.gui.MenuItems.createControlItem;
import static me.happy.rustbeds.gui.MenuItems.fillBottomRow;
import static me.happy.rustbeds.gui.MenuItems.fillInventory;
import static me.happy.rustbeds.utils.BedsUtils.consumeRespawnAnchorCharge;
import static me.happy.rustbeds.utils.BedsUtils.getMaxNumberOfBeds;
import static me.happy.rustbeds.utils.BedsUtils.inspectLoadedRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.inspectRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.removePlayerBed;
import static me.happy.rustbeds.utils.PlayerUtils.getOfflinePlayerName;
import static me.happy.rustbeds.utils.PlayerUtils.getRespawnWorldName;
import static me.happy.rustbeds.utils.PlayerUtils.isKnownPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.loadPlayerBedsData;
import static me.happy.rustbeds.utils.PlayerUtils.readPendingSpawn;
import static me.happy.rustbeds.utils.PlayerUtils.sendLegacyImportFailure;
import static me.happy.rustbeds.utils.PlayerUtils.savePlayerBedsData;
import static me.happy.rustbeds.utils.PlayerUtils.sendStorageFailure;
import static me.happy.rustbeds.utils.PlayerUtils.setPropPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.undoPropPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.writePendingSpawn;
import static me.happy.rustbeds.utils.RespawnSafetyUtils.requestNearbyChunks;
import static me.happy.rustbeds.utils.RespawnSafetyUtils.searchLoadedTerrain;
import static me.happy.rustbeds.utils.RunCommandUtils.runCommandOnSpawn;
import static me.happy.rustbeds.utils.TeleportUtils.teleport;

public class RespawnMenuHandler implements Listener {
    public static final String PENDING_REQUESTS_COMMAND = "/beds requests";

    private static final int LIST_SIZE = 54;
    private static final int ACTION_SIZE = 27;
    private static final int PAGE_SIZE = 45;

    private static final int PREVIOUS_PAGE_SLOT = 45;
    private static final int INFO_SLOT = 47;
    private static final int PRIMARY_ACTION_SLOT = 49;
    private static final int CLOSE_SLOT = 51;
    private static final int NEXT_PAGE_SLOT = 53;

    private static final int ACTION_RENAME_SLOT = 10;
    private static final int ACTION_PRIMARY_SLOT = 12;
    private static final int ACTION_PREVIEW_SLOT = 13;
    private static final int ACTION_SHARE_SLOT = 16;
    private static final int ACTION_BACK_SLOT = 18;
    private static final int ACTION_REMOVE_SLOT = 26;

    private static final int INVITE_ACCEPT_SLOT = 11;
    private static final int INVITE_PREVIEW_SLOT = 13;
    private static final int INVITE_DENY_SLOT = 15;
    private static final int INVITE_BACK_SLOT = 18;

    private static final Map<UUID, BedMenuSession> ACTIVE_SESSIONS = new HashMap<>();

    private static RustBeds plugin;
    private final JavaMenuClicks javaClicks = new JavaMenuClicks();

    public RespawnMenuHandler(RustBeds plugin) {
        RespawnMenuHandler.plugin = plugin;
    }

    public static void openCommandMenu(Player player) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session != null && session.getMode() == SessionMode.RESPAWN) {
            if (session.respawnPhase == RespawnPhase.CHOOSING) {
                session.scheduleTransition(0L, () -> showListMenu(player, session.getListPage()));
            } else if (session.respawnPhase == RespawnPhase.RECOVERY) {
                recoverPendingRespawn(player);
            }
            return;
        }

        if (player.getPersistentDataContainer().has(PluginKeys.spawnLoc())) {
            recoverPendingRespawn(player);
        } else {
            openManageMenu(player, 0);
        }
    }

    public static void openPendingRequestsMenu(Player player) {
        showShareInviteListMenu(player, 0);
    }

    static boolean canOpenManagement(Player player) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.getMode() == SessionMode.MANAGE) {
            return true;
        }
        player.sendMessage(ChatColor.YELLOW + plugin.message("respawn-menu-finish-first",
                "Finish choosing where to respawn before managing respawn points."));
        return false;
    }

    static void discardRespawnSession(Player player) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session != null && session.getMode() == SessionMode.RESPAWN) {
            cancelSession(player.getUniqueId());
        }
    }

    static Location beginRespawnMenu(Player player, Location defaultRespawn, long openDelayTicks, boolean skyRequested,
            Location deathLocation) {
        UUID playerId = player.getUniqueId();
        cancelSession(playerId);

        BedMenuSession session = new BedMenuSession(player, SessionMode.RESPAWN, deathLocation);
        session.defaultSpawn = PendingSpawn.fromLocation(defaultRespawn);
        writePendingSpawn(player, session.defaultSpawn);
        MenuPage firstPage = getMenuPage(player, 0);
        session.offerSelection = hasMenuChoices(session, firstPage);
        session.openDelayTicks = Math.max(0L, openDelayTicks);
        session.respawnPhase = RespawnPhase.AWAITING_POST_RESPAWN;
        ACTIVE_SESSIONS.put(playerId, session);

        if (skyRequested && firstPage.entries().stream().anyMatch(entry -> entry.status() == BedStatus.AVAILABLE)) {
            double skyY = Math.min(defaultRespawn.getWorld().getMaxHeight() - 1, defaultRespawn.getY() + 300);
            if (skyY > defaultRespawn.getY()) {
                session.requestedSkyLocation = defaultRespawn.clone();
                session.requestedSkyLocation.setY(skyY);
                return session.requestedSkyLocation.clone();
            }
        }
        return defaultRespawn;
    }

    private static void showInitialRespawnMenu(BedMenuSession session) {
        Player player = session.player;
        setPropPlayer(player);
        session.respawnPhase = RespawnPhase.CHOOSING;
        if (!showListMenu(player, 0)) {
            return;
        }
        player.sendActionBar(Component.text(stripColors(plugin.message("respawn-menu-prompt", "Choose a respawn bed")))
                .color(NamedTextColor.GOLD)
                .decorate(TextDecoration.BOLD));
        scheduleRespawnTimeout(player, session);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPostRespawn(PlayerPostRespawnEvent event) {
        Player player = event.getPlayer();
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.player != player
                || session.respawnPhase != RespawnPhase.AWAITING_POST_RESPAWN) {
            return;
        }
        session.respawnPhase = RespawnPhase.WAITING_TO_OPEN;
        Location postRespawnLocation = event.getRespawnLocation().clone();
        if (session.requestedSkyLocation != null && stillAtSkyLocation(postRespawnLocation, session.requestedSkyLocation)) {
            // The confirmed sky location is a staging point. Recovery still uses the original ground destination.
            session.skyLocation = postRespawnLocation;
            PlayerUtils.holdRespawnInSky(player);
        } else {
            if (!PlayerRespawnListener.managesRespawnIn(plugin, postRespawnLocation.getWorld())) {
                player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                discardRespawnSession(player);
                return;
            }
            PendingSpawn confirmed = PendingSpawn.fromLocation(postRespawnLocation);
            boolean changedWorld = !session.defaultSpawn.worldName().equals(confirmed.worldName());
            session.defaultSpawn = confirmed;
            writePendingSpawn(player, confirmed);
            if (changedWorld && !plugin.getConfig().getBoolean("link-worlds")) {
                session.offerSelection = hasMenuChoices(session, getMenuPage(player, 0));
            }
        }
        if (!session.offerSelection) {
            sendPlayerToDefaultRespawn(player, false);
            return;
        }
        boolean bedrock = plugin.getBedrockMenus().isBedrockPlayer(player);
        session.scheduleTransition(session.openDelayTicks, () -> {
            if (!plugin.isWorldEnabled(session.defaultSpawn.worldName())) {
                sendPlayerToDefaultRespawn(player, false);
                return;
            }
            if (bedrock) {
                // Flush the post-respawn position through Geyser before sending the form.
                player.teleport(postRespawnLocation);
                session.scheduleTransition(2L, () -> showInitialRespawnMenu(session));
            } else {
                showInitialRespawnMenu(session);
            }
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSkyRespawnMove(PlayerMoveEvent event) {
        BedMenuSession session = ACTIVE_SESSIONS.get(event.getPlayer().getUniqueId());
        if (session == null || session.player != event.getPlayer()
                || session.skyLocation == null || !event.hasChangedPosition()) {
            return;
        }

        Location heldLocation = session.skyLocation.clone();
        heldLocation.setYaw(event.getTo().getYaw());
        heldLocation.setPitch(event.getTo().getPitch());
        event.setTo(heldLocation);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSkyRespawnFlightToggle(PlayerToggleFlightEvent event) {
        BedMenuSession session = ACTIVE_SESSIONS.get(event.getPlayer().getUniqueId());
        if (session != null && session.player == event.getPlayer()
                && session.skyLocation != null && !event.isFlying()) {
            event.setCancelled(true);
        }
    }

    public static void openManageMenu(Player player, int page) {
        if (!canOpenManagement(player)) {
            return;
        }
        UUID playerId = player.getUniqueId();
        BedMenuSession session = ACTIVE_SESSIONS.get(playerId);
        if (session == null) {
            ACTIVE_SESSIONS.put(playerId, new BedMenuSession(player, SessionMode.MANAGE, null));
        }

        showListMenu(player, page);
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent event) {
        InventoryView view = event.getView();
        if (!(view.getTopInventory().getHolder(false) instanceof RespawnMenuHolder holder)) {
            return;
        }

        event.setCancelled(true);
        if (event.getRawSlot() < 0 || event.getRawSlot() >= view.getTopInventory().getSize()
                || !(event.getWhoClicked() instanceof Player player) || !holder.getPlayerId().equals(player.getUniqueId())) {
            return;
        }

        BedMenuSession session = ACTIVE_SESSIONS.get(holder.getPlayerId());
        if (session == null || !session.canUseView(player, holder)) {
            return;
        }

        Selection selection = readSelection(holder, event.getRawSlot(), event.getCurrentItem());
        if (selection != null) {
            javaClicks.queue(plugin, player, view, () -> {
                if (session.canUseView(player, holder) && isOpenInventory(player, holder)) {
                    selectMenuSlot(player, holder, selection);
                }
            });
        }
    }

    private static Selection readSelection(RespawnMenuHolder holder, int slot, ItemStack item) {
        var viewType = holder.getViewType();
        boolean control = switch (viewType) {
            case RESPAWN_LIST, MANAGE_LIST -> slot == PREVIOUS_PAGE_SLOT || slot == NEXT_PAGE_SLOT
                    || slot == PRIMARY_ACTION_SLOT || slot == CLOSE_SLOT;
            case SHARE_LIST, SHARE_INVITE_LIST -> slot == PREVIOUS_PAGE_SLOT || slot == NEXT_PAGE_SLOT
                    || slot == PRIMARY_ACTION_SLOT;
            case ACTIONS -> slot == ACTION_BACK_SLOT || slot == ACTION_RENAME_SLOT || slot == ACTION_PRIMARY_SLOT
                    || slot == ACTION_REMOVE_SLOT
                    || (slot == ACTION_SHARE_SLOT && item != null && item.getType() == Material.PLAYER_HEAD);
            case SHARE_INVITE_ACTIONS -> slot == INVITE_BACK_SLOT || slot == INVITE_DENY_SLOT
                    || (slot == INVITE_ACCEPT_SLOT && item != null && item.getType() == Material.LIME_CONCRETE);
        };
        if (control) {
            return new Selection(slot, holder.getBedUuid());
        }
        if (item == null || !item.hasItemMeta()) {
            return null;
        }

        var data = item.getItemMeta().getPersistentDataContainer();
        String rowId = switch (viewType) {
            case RESPAWN_LIST -> data.has(PluginKeys.menuStatus(), PersistentDataType.STRING)
                    ? data.get(PluginKeys.uuid(), PersistentDataType.STRING) : null;
            case MANAGE_LIST -> data.get(PluginKeys.uuid(), PersistentDataType.STRING);
            case SHARE_LIST -> data.get(PluginKeys.sharePlayer(), PersistentDataType.STRING);
            case SHARE_INVITE_LIST -> data.get(PluginKeys.shareInvite(), PersistentDataType.STRING);
            case ACTIONS, SHARE_INVITE_ACTIONS -> null;
        };
        return rowId == null ? null : new Selection(slot, rowId);
    }

    private static void selectBedrockSlot(Player player, BedMenuSession session, RespawnMenuHolder holder, int slot) {
        Selection selection = readSelection(holder, slot, holder.getInventory().getItem(slot));
        if (selection == null) {
            return;
        }
        if (holder.getViewType() == RespawnMenuHolder.ViewType.RESPAWN_LIST && selection.rowId() != null) {
            session.scheduleTransition(0L, () -> {
                if (session.canUseView(player, holder)) {
                    selectMenuSlot(player, holder, selection);
                }
            });
            return;
        }
        selectMenuSlot(player, holder, selection);
    }

    private static void selectMenuSlot(Player player, RespawnMenuHolder holder, Selection selection) {
        int slot = selection.slot();
        String rowId = selection.rowId();
        switch (holder.getViewType()) {
            case RESPAWN_LIST -> handleRespawnListClick(player, slot, rowId, holder);
            case MANAGE_LIST -> handleManageListClick(player, slot, rowId, holder);
            case ACTIONS -> handleActionMenuClick(player, slot, rowId, holder);
            case SHARE_LIST -> handleShareMenuClick(player, slot, rowId, holder);
            case SHARE_INVITE_LIST -> handleShareInviteListClick(player, slot, rowId, holder);
            case SHARE_INVITE_ACTIONS -> handleShareInviteActionClick(player, slot, rowId, holder);
        }
    }

    @EventHandler
    public void onMenuClose(InventoryCloseEvent event) {
        javaClicks.discard(event.getView());
        if (!(event.getInventory().getHolder() instanceof RespawnMenuHolder holder)) {
            return;
        }

        Player player = (Player) event.getPlayer();
        if (!holder.getPlayerId().equals(player.getUniqueId())) {
            return;
        }

        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || !session.canUseView(player, holder)) {
            return;
        }
        closeMenu(session);
    }

    private static void closeMenu(BedMenuSession session) {
        if (!session.isCurrent()) {
            return;
        }
        session.view = null;
        if (session.getMode() == SessionMode.RESPAWN) {
            session.scheduleTransition(0L, () -> {
                if (session.view == null) {
                    sendPlayerToDefaultRespawn(session.player, false);
                }
            });
            return;
        }

        cancelSession(session.player.getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        cancelSession(player.getUniqueId());
        undoPropPlayer(player);
        plugin.getBedrockMenus().forget(player.getUniqueId());
    }

    private static void handleRespawnListClick(Player player, int slot, String rowId, RespawnMenuHolder holder) {
        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> showListMenu(player, holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT, CLOSE_SLOT -> sendPlayerToDefaultRespawn(player, false);
            case NEXT_PAGE_SLOT -> showListMenu(player, holder.getPage() + 1);
            default -> trySavedPoint(player, rowId, false, true);
        }
    }

    private static void handleManageListClick(Player player, int slot, String rowId, RespawnMenuHolder holder) {
        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> showListMenu(player, holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT -> {
                cancelSession(player.getUniqueId());
                player.closeInventory();
            }
            case CLOSE_SLOT -> {
                if (!getPendingShareInvites(player).isEmpty()) {
                    showShareInviteListMenu(player, 0);
                }
            }
            case NEXT_PAGE_SLOT -> showListMenu(player, holder.getPage() + 1);
            default -> showManageActionMenu(player, holder.getPage(), rowId);
        }
    }

    private static void handleActionMenuClick(Player player, int slot, String bedUuid, RespawnMenuHolder holder) {
        if (bedUuid == null) {
            openManageMenu(player, holder.getPage());
            return;
        }

        BedMenuEntry entry = getMenuEntry(player, bedUuid);
        if (entry == null) {
            openManageMenu(player, holder.getPage());
            return;
        }

        switch (slot) {
            case ACTION_BACK_SLOT -> openManageMenu(player, holder.getPage());
            case ACTION_RENAME_SLOT -> {
                if (!entry.status().isPointVerified()) {
                    return;
                }

                cancelSession(player.getUniqueId());
                BedMenuInputListener.beginRenamePrompt(player, bedUuid, holder.getPage(), entry.displayName());
            }
            case ACTION_PRIMARY_SLOT -> {
                if (!entry.status().isPointVerified()
                        || entry.status() == BedStatus.DISABLED
                        || entry.bedData().isPrimary()) {
                    return;
                }

                if (!setPrimaryBed(player, bedUuid)) {
                    openManageMenu(player, holder.getPage());
                    return;
                }

                player.sendMessage(ChatColor.YELLOW + plugin.message("bed-primary-set-successfully-message",
                        "Primary bed set successfully!"));
                showManageActionMenu(player, holder.getPage(), bedUuid);
            }
            case ACTION_SHARE_SLOT -> {
                if (!plugin.getConfig().getBoolean("bed-sharing")) {
                    sendSharingDisabled(player);
                    showManageActionMenu(player, holder.getPage(), bedUuid);
                    return;
                }
                if (!entry.status().isPointVerified()) {
                    player.sendMessage(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
                    showManageActionMenu(player, holder.getPage(), bedUuid);
                    return;
                }

                showShareMenu(player, bedUuid, 0);
            }
            case ACTION_REMOVE_SLOT -> {
                try {
                    BedData removedPoint = removePlayerBed(bedUuid, player);
                    if (removedPoint != null) {
                        AuditLog.logPlayerRemove(player, bedUuid, removedPoint);
                        player.sendMessage(ChatColor.YELLOW
                                + plugin.message("bed-removed-successfully-message", "Bed removed successfully!"));
                    }
                } catch (SQLException exception) {
                    sendStorageFailure(player, exception);
                    return;
                }
                openManageMenu(player, holder.getPage());
            }
            default -> {
            }
        }
    }

    private static void handleShareMenuClick(Player player, int slot, String rowId, RespawnMenuHolder holder) {
        String bedUuid = holder.getBedUuid();
        if (bedUuid == null) {
            openManageMenu(player, getListPage(player));
            return;
        }
        if (slot != PRIMARY_ACTION_SLOT && !canSendShareInvite(player, holder.transfersOwnership())) {
            showManageActionMenu(player, getListPage(player), bedUuid);
            return;
        }

        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> showShareMenu(player, bedUuid, holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT -> showManageActionMenu(player, getListPage(player), bedUuid);
            case NEXT_PAGE_SLOT -> showShareMenu(player, bedUuid, holder.getPage() + 1);
            default -> {
                UUID targetId = parseUuid(rowId);
                if (targetId == null) {
                    return;
                }

                OfflinePlayer receiver = Bukkit.getOfflinePlayer(targetId);
                if (sendShareInvite(player, receiver, bedUuid, holder.transfersOwnership())) {
                    openManageMenu(player, getListPage(player));
                } else {
                    showManageActionMenu(player, getListPage(player), bedUuid);
                }
            }
        }
    }

    private static void handleShareInviteListClick(Player player, int slot, String rowId,
            RespawnMenuHolder holder) {
        switch (slot) {
            case PREVIOUS_PAGE_SLOT -> showShareInviteListMenu(player, holder.getPage() - 1);
            case PRIMARY_ACTION_SLOT -> openManageMenu(player, getListPage(player));
            case NEXT_PAGE_SLOT -> showShareInviteListMenu(player, holder.getPage() + 1);
            default -> {
                UUID inviteId = parseUuid(rowId);
                if (inviteId == null) {
                    return;
                }

                showShareInviteActionMenu(player, holder.getPage(), inviteId);
            }
        }
    }

    private static void handleShareInviteActionClick(Player player, int slot, String rowId, RespawnMenuHolder holder) {
        UUID inviteId = parseUuid(rowId);
        if (inviteId == null) {
            showShareInviteListMenu(player, holder.getPage());
            return;
        }

        ShareInvite invite = plugin.getPlayerBedStore().getShareInvite(inviteId);
        switch (slot) {
            case INVITE_BACK_SLOT -> showShareInviteListMenu(player, holder.getPage());
            case INVITE_ACCEPT_SLOT -> {
                applyShareInvite(player, invite);
                showShareInviteListMenu(player, holder.getPage());
            }
            case INVITE_DENY_SLOT -> {
                if (!isUsableInvite(player, invite)) {
                    showShareInviteListMenu(player, holder.getPage());
                    return;
                }

                denyShareInvite(player, invite);
                showShareInviteListMenu(player, holder.getPage());
            }
            default -> {
            }
        }
    }

    private static boolean showListMenu(Player player, int requestedPage) {
        return showListMenu(player, requestedPage, false);
    }

    private static boolean showListMenu(Player player, int requestedPage, boolean details) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null) {
            return false;
        }
        if (session.getMode() == SessionMode.RESPAWN && !plugin.isWorldEnabled(session.defaultSpawn.worldName())) {
            sendPlayerToDefaultRespawn(player, false);
            return false;
        }

        return showListMenu(player, session, getMenuPage(player, requestedPage), details);
    }

    private static boolean showListMenu(Player player, BedMenuSession session, MenuPage page, boolean details) {
        if (!hasMenuChoices(session, page)) {
            handleEmptyMenu(player, session.getMode());
            return false;
        }

        RespawnMenuHolder.ViewType viewType = session.getMode() == SessionMode.RESPAWN
                ? RespawnMenuHolder.ViewType.RESPAWN_LIST
                : RespawnMenuHolder.ViewType.MANAGE_LIST;

        RespawnMenuHolder holder = new RespawnMenuHolder(player.getUniqueId(), viewType, page.index(), null);
        String title = session.getMode() == SessionMode.RESPAWN
                ? plugin.message("menu-title", "Beds")
                : plugin.message("manage-menu-title", "Manage beds");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderListMenu(inventory, page, session);
        session.setListPage(page.index());
        boolean shown = presentMenu(player, holder, title, INFO_SLOT,
                slot -> slot < page.entries().size() ? page.entries().get(slot) : null,
                details, showDetails -> showListMenu(player, page.index(), showDetails));
        if (shown && isOpenInventory(player, holder)) {
            syncRefreshTask(session, hasDynamicEntries(page.entries()));
        }
        return shown;
    }

    private static void showManageActionMenu(Player player, int listPage, String bedUuid) {
        showManageActionMenu(player, listPage, bedUuid, false);
    }

    private static void showManageActionMenu(Player player, int listPage, String bedUuid, boolean details) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.getMode() != SessionMode.MANAGE) {
            openManageMenu(player, listPage);
            return;
        }

        BedMenuEntry entry = getMenuEntry(player, bedUuid);
        if (entry == null) {
            openManageMenu(player, listPage);
            return;
        }

        session.setListPage(listPage);
        session.cancelRefreshTask();

        RespawnMenuHolder holder = new RespawnMenuHolder(player.getUniqueId(), RespawnMenuHolder.ViewType.ACTIONS,
                listPage, bedUuid);
        String title = plugin.message("bed-actions-title", "Manage bed");
        Inventory inventory = MenuItems.createInventory(holder, ACTION_SIZE, title);
        holder.setInventory(inventory);

        renderActionMenu(inventory, entry);
        presentMenu(player, holder, title, ACTION_PREVIEW_SLOT,
                slot -> slot == ACTION_PREVIEW_SLOT ? entry : null,
                details, showDetails -> showManageActionMenu(player, listPage, bedUuid, showDetails));
    }

    private static void showShareMenu(Player player, String bedUuid, int requestedPage) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.getMode() != SessionMode.MANAGE) {
            openManageMenu(player, 0);
            return;
        }

        BedMenuEntry entry = getMenuEntry(player, bedUuid);
        if (entry == null) {
            openManageMenu(player, session.getListPage());
            return;
        }
        if (!entry.status().isPointVerified()) {
            player.sendMessage(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
            showManageActionMenu(player, session.getListPage(), bedUuid);
            return;
        }

        List<OfflinePlayer> candidates;
        try {
            candidates = getShareCandidates(player, bedUuid);
        } catch (SQLException exception) {
            sendStorageFailure(player, exception);
            return;
        }
        int totalPages = Math.max(1, (int) Math.ceil(candidates.size() / (double) PAGE_SIZE));
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        session.cancelRefreshTask();

        RespawnMenuHolder holder = new RespawnMenuHolder(player.getUniqueId(), RespawnMenuHolder.ViewType.SHARE_LIST,
                page, bedUuid, plugin.getConfig().getBoolean("exclusive-bed"));
        String title = sharingModeMessage("bed-share-title", "Share bed", "bed-transfer-title", "Transfer respawn");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderShareMenu(inventory, candidates, page, totalPages);
        presentMenu(player, holder, title, INFO_SLOT);
    }

    private static void showShareInviteListMenu(Player player, int requestedPage) {
        if (!canOpenManagement(player)) {
            return;
        }
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null) {
            session = new BedMenuSession(player, SessionMode.MANAGE, null);
            ACTIVE_SESSIONS.put(player.getUniqueId(), session);
        }

        List<ShareInvite> invites = new ArrayList<>(getPendingShareInvites(player));
        invites.sort(shareInviteSenderComparator());
        if (invites.isEmpty()) {
            if (getMenuPoints(player).isEmpty()) {
                cancelSession(player.getUniqueId());
                player.closeInventory();
                player.sendMessage(ChatColor.YELLOW + sharingModeMessage("bed-share-invites-empty",
                        "You have no pending share requests.", "bed-transfer-invites-empty",
                        "You have no pending transfer requests."));
                return;
            }

            openManageMenu(player, getListPage(player));
            return;
        }

        int totalPages = Math.max(1, (int) Math.ceil(invites.size() / (double) PAGE_SIZE));
        int page = Math.max(0, Math.min(requestedPage, totalPages - 1));

        session.cancelRefreshTask();

        RespawnMenuHolder holder = new RespawnMenuHolder(player.getUniqueId(),
                RespawnMenuHolder.ViewType.SHARE_INVITE_LIST, page, null);
        String title = sharingModeMessage("bed-share-invites-title", "Share requests",
                "bed-transfer-invites-title", "Transfer requests");
        Inventory inventory = MenuItems.createInventory(holder, LIST_SIZE, title);
        holder.setInventory(inventory);

        renderShareInviteListMenu(inventory, invites, page, totalPages);
        int startIndex = page * PAGE_SIZE;
        int pointCount = Math.min(PAGE_SIZE, invites.size() - startIndex);
        presentMenu(player, holder, title, INFO_SLOT,
                slot -> slot < pointCount ? getInviteBedEntry(invites.get(startIndex + slot), false) : null,
                false, null);
    }

    private static void showShareInviteActionMenu(Player player, int listPage, UUID inviteId) {
        showShareInviteActionMenu(player, listPage, inviteId, false);
    }

    private static void showShareInviteActionMenu(Player player, int listPage, UUID inviteId, boolean details) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.getMode() != SessionMode.MANAGE) {
            openManageMenu(player, 0);
            return;
        }

        ShareInvite invite = plugin.getPlayerBedStore().getShareInvite(inviteId);
        if (!isUsableInvite(player, invite)) {
            showShareInviteListMenu(player, listPage);
            return;
        }

        session.cancelRefreshTask();

        RespawnMenuHolder holder = new RespawnMenuHolder(player.getUniqueId(),
                RespawnMenuHolder.ViewType.SHARE_INVITE_ACTIONS, listPage, invite.inviteId().toString());
        String title = inviteModeMessage(invite, "bed-share-invite-actions-title", "Share request",
                "bed-transfer-invite-actions-title", "Transfer request");
        Inventory inventory = MenuItems.createInventory(holder, ACTION_SIZE, title);
        holder.setInventory(inventory);

        BedMenuEntry entry = getInviteBedEntry(invite, !details && !plugin.getBedrockMenus().isBedrockPlayer(player));
        renderShareInviteActionMenu(inventory, invite, entry);
        presentMenu(player, holder, title, INVITE_PREVIEW_SLOT,
                slot -> slot == INVITE_PREVIEW_SLOT ? entry : null,
                details, showDetails -> showShareInviteActionMenu(player, listPage, inviteId, showDetails));
    }

    private static void presentMenu(Player player, RespawnMenuHolder holder, String title, int informationSlot) {
        presentMenu(player, holder, title, informationSlot, slot -> null, false, null);
    }

    private static boolean presentMenu(Player player, RespawnMenuHolder holder, String title, int informationSlot,
            IntFunction<BedMenuEntry> pointAtSlot, boolean details, Consumer<Boolean> openPointView) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        RespawnMenuHolder previousView = session.view;
        session.view = holder;
        Inventory inventory = holder.getInventory();
        Delivery delivery = plugin.getBedrockMenus().open(player, inventory, title, informationSlot, session, pointAtSlot,
                () -> session.canUseView(player, holder),
                slot -> selectBedrockSlot(player, session, holder, slot), () -> closeMenu(session),
                details, openPointView);
        return switch (delivery) {
            case SENT -> {
                session.cancelRefreshTask();
                yield session.canUseView(player, holder);
            }
            case FAILED -> {
                session.view = previousView;
                if (session.getMode() == SessionMode.RESPAWN) {
                    player.sendMessage(ChatColor.RED + plugin.message("bedrock-respawn-menu-failed",
                            "Could not open the Bedrock respawn menu. Using your default spawn."));
                    sendPlayerToDefaultRespawn(player, false);
                } else {
                    player.sendMessage(ChatColor.RED + plugin.message("bedrock-manage-menu-failed",
                            "Could not open the Bedrock management menu. Use /beds to try again."));
                    cancelSession(player.getUniqueId());
                }
                yield false;
            }
            case UNSUPPORTED -> {
                if (player.openInventory(inventory) != null) {
                    yield session.canUseView(player, holder);
                }
                if (isOpenInventory(player, previousView)) {
                    session.view = previousView;
                } else {
                    closeMenu(session);
                }
                yield false;
            }
        };
    }

    private static boolean isOpenInventory(Player player, RespawnMenuHolder holder) {
        return holder != null && player.getOpenInventory().getTopInventory().getHolder(false) == holder;
    }

    private static void renderListMenu(Inventory inventory, MenuPage menuPage, BedMenuSession session) {
        inventory.clear();
        fillBottomRow(inventory);

        int page = menuPage.index();
        int totalPages = menuPage.totalPages();
        for (int slot = 0; slot < menuPage.entries().size(); slot++) {
            inventory.setItem(slot, createBedListItem(menuPage.entries().get(slot), session));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        if (session.getMode() == SessionMode.RESPAWN) {
            inventory.setItem(INFO_SLOT, createControlItem(Material.COMPASS,
                    ChatColor.GOLD + plugin.message("respawn-menu-page", "Page {1}/{2}")
                            .replace("{1}", Integer.toString(page + 1))
                            .replace("{2}", Integer.toString(totalPages)),
                    List.of(ChatColor.GRAY + plugin.message("respawn-menu-prompt", "Choose a respawn bed"))));
            inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.GRASS_BLOCK,
                    ChatColor.YELLOW + plugin.message("respawn-menu-spawn", "Respawn at spawn"),
                    List.of(ChatColor.GRAY + plugin.message("respawn-menu-spawn-lore",
                            "Leave this menu and use the normal respawn point."))));
            inventory.setItem(CLOSE_SLOT, createControlItem(Material.BARRIER,
                    ChatColor.RED + plugin.message("respawn-menu-close", "Close menu"),
                    List.of(ChatColor.GRAY + plugin.message("respawn-menu-close-lore",
                            "Close now and default to your normal respawn point."))));
        } else {
            inventory.setItem(INFO_SLOT, createControlItem(Material.BOOK,
                    ChatColor.GOLD + plugin.message("manage-menu-page", "Beds {1}/{2}")
                            .replace("{1}", Integer.toString(page + 1))
                            .replace("{2}", Integer.toString(totalPages)),
                    List.of(ChatColor.GRAY + sharingModeMessage("manage-menu-prompt",
                            "Click a bed to rename, remove, or share it.", "manage-menu-prompt-transfer",
                            "Click a bed to rename, remove, or transfer it."))));
            inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.BARRIER,
                    ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                    List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore",
                            "Close the beds management menu."))));
            List<ShareInvite> invites = getPendingShareInvites(Bukkit.getPlayer(
                    ((RespawnMenuHolder) inventory.getHolder()).getPlayerId()));
            if (!invites.isEmpty()) {
                inventory.setItem(CLOSE_SLOT, createShareInvitesButton(invites.size()));
            }
        }

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static void renderActionMenu(Inventory inventory, BedMenuEntry entry) {
        fillInventory(inventory, Material.GRAY_STAINED_GLASS_PANE, ChatColor.DARK_GRAY + " ");

        inventory.setItem(ACTION_PREVIEW_SLOT, createBedPreviewItem(entry));
        inventory.setItem(ACTION_RENAME_SLOT, createActionItem(
                entry.status().isPointVerified() ? Material.NAME_TAG : Material.GRAY_DYE,
                entry.status().isPointVerified(),
                plugin.message("bed-action-rename", "Rename bed"),
                plugin.message("bed-action-rename-lore", "Rename this saved bed.")));
        inventory.setItem(ACTION_PRIMARY_SLOT, createPrimaryActionItem(entry));
        if (plugin.getConfig().getBoolean("bed-sharing")) {
            inventory.setItem(ACTION_SHARE_SLOT, createShareActionItem(entry));
        }
        inventory.setItem(ACTION_BACK_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to beds"), List.of()));
        inventory.setItem(ACTION_REMOVE_SLOT, createActionItem(Material.BARRIER, true,
                plugin.message("bed-action-remove", "Remove bed"),
                plugin.message("bed-action-remove-lore", "Remove this bed from your saved list.")));
    }

    private static void renderShareMenu(Inventory inventory, List<OfflinePlayer> candidates, int page, int totalPages) {
        inventory.clear();
        fillBottomRow(inventory);

        int startIndex = page * PAGE_SIZE;
        int endIndex = Math.min(startIndex + PAGE_SIZE, candidates.size());
        for (int slot = 0; slot + startIndex < endIndex; slot++) {
            inventory.setItem(slot, createPlayerItem(candidates.get(startIndex + slot)));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.GRAY + sharingModeMessage("bed-share-prompt",
                "Choose a player to receive a share request.", "bed-transfer-prompt",
                "Choose a player to receive a transfer request."));
        if (candidates.isEmpty()) {
            lore.add(ChatColor.RED + plugin.message("bed-share-no-players", "No other known players are available."));
        }
        inventory.setItem(INFO_SLOT, createControlItem(Material.PLAYER_HEAD,
                ChatColor.GOLD + plugin.message("bed-share-page", "Players {1}/{2}")
                        .replace("{1}", Integer.toString(page + 1))
                        .replace("{2}", Integer.toString(totalPages)),
                lore));
        inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to beds"),
                List.of(ChatColor.GRAY + plugin.message("bed-share-back-lore", "Return to the selected bed."))));

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static void renderShareInviteListMenu(Inventory inventory, List<ShareInvite> invites, int page,
            int totalPages) {
        inventory.clear();
        fillBottomRow(inventory);

        int startIndex = page * PAGE_SIZE;
        int endIndex = Math.min(startIndex + PAGE_SIZE, invites.size());
        for (int slot = 0; slot + startIndex < endIndex; slot++) {
            inventory.setItem(slot, createShareInviteItem(invites.get(startIndex + slot)));
        }

        if (page > 0) {
            inventory.setItem(PREVIOUS_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of()));
        }

        inventory.setItem(INFO_SLOT, createControlItem(Material.WRITABLE_BOOK,
                ChatColor.GOLD + plugin.message("bed-share-invites-page", "Requests {1}/{2}")
                        .replace("{1}", Integer.toString(page + 1))
                        .replace("{2}", Integer.toString(totalPages)),
                List.of(ChatColor.GRAY + sharingModeMessage("bed-share-invites-prompt",
                        "Choose a share request to review.", "bed-transfer-invites-prompt",
                        "Choose a transfer request to review."))));
        inventory.setItem(PRIMARY_ACTION_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to points"),
                List.of(ChatColor.GRAY + plugin.message("bed-share-invites-back-lore",
                        "Return to your saved respawn points."))));

        if (page < totalPages - 1) {
            inventory.setItem(NEXT_PAGE_SLOT, createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of()));
        }
    }

    private static void renderShareInviteActionMenu(Inventory inventory, ShareInvite invite, BedMenuEntry entry) {
        fillInventory(inventory, Material.GRAY_STAINED_GLASS_PANE, ChatColor.DARK_GRAY + " ");

        inventory.setItem(INVITE_PREVIEW_SLOT, createShareInvitePreviewItem(invite, entry));
        String blockedReason = sharingPolicyMessage(invite.transferOwnership());
        if (blockedReason == null && (entry == null || !entry.status().isPointVerified())) {
            BedStatus status = entry == null ? BedStatus.MISSING : entry.status();
            blockedReason = status.pointUnavailableMessage(plugin);
        }
        boolean canAccept = blockedReason == null;
        inventory.setItem(INVITE_ACCEPT_SLOT, createActionItem(canAccept ? Material.LIME_CONCRETE : Material.BARRIER,
                canAccept,
                plugin.message("bed-share-invite-accept", "Accept"),
                canAccept ? inviteModeMessage(invite, "bed-share-invite-accept-lore",
                        "Add this shared respawn point to your list.", "bed-transfer-invite-accept-lore",
                        "Add this transferred respawn point to your list.") : blockedReason));
        inventory.setItem(INVITE_DENY_SLOT, createActionItem(Material.RED_CONCRETE, true,
                plugin.message("bed-share-invite-deny", "Deny"),
                inviteModeMessage(invite, "bed-share-invite-deny-lore", "Decline this share request.",
                        "bed-transfer-invite-deny-lore", "Decline this transfer request.")));
        inventory.setItem(INVITE_BACK_SLOT, createControlItem(Material.ARROW,
                ChatColor.YELLOW + plugin.message("bed-action-back", "Back to points"), List.of()));
    }

    private static ItemStack createBedListItem(BedMenuEntry entry, BedMenuSession session) {
        ItemStack item = new ItemStack(entry.displayMaterial(), entry.displayAmount());
        ItemMeta meta = item.getItemMeta();

        MenuItems.setName(meta, switch (entry.status()) {
            case AVAILABLE -> ChatColor.GREEN + entry.displayName();
            case COOLDOWN -> ChatColor.GOLD + entry.displayName();
            case DEPLETED, DISABLED, MISSING, UNVERIFIABLE, OBSTRUCTED -> ChatColor.RED + entry.displayName();
        });
        MenuItems.setLore(meta, buildBedLore(entry, session));

        PersistentDataContainer data = meta.getPersistentDataContainer();
        data.set(PluginKeys.uuid(), PersistentDataType.STRING, entry.uuid());
        data.set(PluginKeys.menuStatus(), PersistentDataType.STRING, entry.status().name());

        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createBedPreviewItem(BedMenuEntry entry) {
        ItemStack item = new ItemStack(entry.displayMaterial(), entry.displayAmount());
        ItemMeta meta = item.getItemMeta();
        MenuItems.setName(meta, ChatColor.YELLOW + entry.displayName());

        List<String> lore = new ArrayList<>();
        boolean hasMetadata = RespawnPointMenuLore.appendMetadataLore(lore, plugin, entry, true);
        if (hasMetadata) {
            lore.add("");
        }
        switch (entry.status()) {
            case AVAILABLE -> lore.add(ChatColor.GREEN + plugin.message("bed-action-ready", "Ready to manage."));
            case COOLDOWN -> lore.add(ChatColor.GOLD + plugin.message("respawn-menu-bed-cooldown", "Available in {1}s.")
                    .replace("{1}", Long.toString(entry.remainingCooldownSeconds())));
            case DEPLETED -> lore.add(ChatColor.RED + plugin.message("respawn-anchor-depleted",
                    "This respawn anchor has no charges."));
            case DISABLED -> lore.add(ChatColor.RED + plugin.message("respawn-anchor-disabled",
                    "Respawn anchors are disabled in config."));
            case MISSING, UNVERIFIABLE -> lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
            case OBSTRUCTED -> lore.add(ChatColor.RED + plugin.message("respawn-menu-bed-obstructed",
                    "Your bed is obstructed. Choose a different registered respawn point."));
        }
        MenuItems.setLore(meta, lore);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createPrimaryActionItem(BedMenuEntry entry) {
        if (!entry.status().isPointVerified() || entry.status() == BedStatus.DISABLED) {
            return createActionItem(Material.GRAY_DYE, false,
                    plugin.message("bed-action-primary", "Set primary"),
                    plugin.message("bed-action-unavailable-lore", "This action is unavailable for this respawn point."));
        }
        if (entry.bedData().isPrimary()) {
            return createActionItem(Material.GRAY_DYE, false,
                    plugin.message("bed-action-primary-selected", "Primary bed"),
                    plugin.message("bed-action-primary-selected-lore", "This is already your primary bed."));
        }

        return createActionItem(Material.NETHER_STAR, true,
                plugin.message("bed-action-primary", "Set primary"),
                plugin.message("bed-action-primary-lore", "Make this your primary bed."));
    }

    private static ItemStack createShareActionItem(BedMenuEntry entry) {
        if (!entry.status().isPointVerified()) {
            return createActionItem(Material.GRAY_DYE, false,
                    sharingModeMessage("bed-action-share", "Share bed", "bed-action-transfer", "Transfer point"),
                    plugin.message("bed-action-unavailable-lore", "This action is unavailable for missing beds."));
        }

        return createActionItem(Material.PLAYER_HEAD, true,
                sharingModeMessage("bed-action-share", "Share bed", "bed-action-transfer", "Transfer point"),
                sharingModeMessage("bed-action-share-lore",
                        "Invite another player to accept this saved respawn point.", "bed-action-transfer-lore",
                        "Invite another player to accept this saved respawn point transfer."));
    }

    private static ItemStack createPlayerItem(OfflinePlayer target) {
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        meta.setOwningPlayer(target);
        MenuItems.setName(meta, (target.isOnline() ? ChatColor.GREEN : ChatColor.RED) + getOfflinePlayerName(target));
        MenuItems.setLore(meta, List.of(ChatColor.GRAY + sharingModeMessage("bed-share-click",
                "Click to send this player a share request.", "bed-transfer-click",
                "Click to send this player a transfer request.")));
        meta.getPersistentDataContainer().set(PluginKeys.sharePlayer(), PersistentDataType.STRING,
                target.getUniqueId().toString());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createShareInvitesButton(int inviteCount) {
        String count = Integer.toString(inviteCount);
        return createControlItem(Material.WRITABLE_BOOK,
                ChatColor.YELLOW + sharingModeMessage("bed-share-invites-button", "Share requests ({1})",
                        "bed-transfer-invites-button", "Transfer requests ({1})")
                        .replace("{1}", count),
                List.of(ChatColor.GRAY + sharingModeMessage("bed-share-invites-button-lore",
                        "Review pending share requests.", "bed-transfer-invites-button-lore",
                        "Review pending transfer requests.")));
    }

    private static ItemStack createShareInviteItem(ShareInvite invite) {
        OfflinePlayer sender = Bukkit.getOfflinePlayer(invite.senderId());
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        meta.setOwningPlayer(sender);
        MenuItems.setName(meta, ChatColor.YELLOW + plugin.message("bed-share-invite-from", "From {1}")
                .replace("{1}", getInviteSenderName(invite)));
        MenuItems.setLore(meta, List.of(
                ChatColor.GRAY + plugin.message("bed-share-invite-expires", "Expires in {1}.")
                        .replace("{1}", formatRemaining(invite.expiresAt())),
                ChatColor.YELLOW + plugin.message("bed-share-invite-click", "Click to review this request.")));
        meta.getPersistentDataContainer().set(PluginKeys.shareInvite(), PersistentDataType.STRING,
                invite.inviteId().toString());
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createShareInvitePreviewItem(ShareInvite invite, BedMenuEntry entry) {
        BedData bedData = entry == null ? null : entry.bedData();
        Material material = bedData == null ? Material.BARRIER : bedData.getBedMaterial();
        ItemStack item = new ItemStack(material, 1);
        ItemMeta meta = item.getItemMeta();
        MenuItems.setName(meta, ChatColor.YELLOW + inviteModeMessage(invite, "bed-share-invite-preview",
                "Shared respawn point", "bed-transfer-invite-preview", "Transferred respawn point"));

        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.BLUE + transferredByLabel(invite, getInviteSenderName(invite)));
        lore.add(ChatColor.GRAY + plugin.message("bed-share-invite-expires", "Expires in {1}.")
                .replace("{1}", formatRemaining(invite.expiresAt())));
        if (bedData == null) {
            lore.add(ChatColor.RED + inviteModeMessage(invite, "bed-share-invite-unavailable",
                    "That shared respawn point is no longer available.", "bed-transfer-invite-unavailable",
                    "That transferred respawn point is no longer available."));
        } else {
            if (!entry.status().isPointVerified()) {
                lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
            }
            if (!plugin.getConfig().getBoolean("disable-bed-world-desc")) {
                lore.add(ChatColor.DARK_PURPLE + bedData.getBedWorld().toUpperCase());
            }
            if (!plugin.getConfig().getBoolean("disable-bed-coords-desc")) {
                lore.add(ChatColor.GRAY + bedData.formatCoords());
            }
            if (entry.maxCharges() > 0) {
                lore.add(RespawnPointMenuLore.anchorChargesLine(plugin, entry));
            }
        }
        MenuItems.setLore(meta, lore);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static boolean setPrimaryBed(Player player, String uuid) {
        PlayerBedsData playerBedsData = getPlayerBedsData(player);
        if (playerBedsData == null || playerBedsData.getPlayerBedData() == null) {
            return false;
        }
        if (!playerBedsData.setPrimaryBed(uuid)) {
            return false;
        }

        if (savePlayerBedsData(player, playerBedsData)) {
            return true;
        }
        sendStorageFailure(player);
        return false;
    }

    private static void trySavedPoint(Player player, String uuid, boolean timedOut, boolean requestChunks) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session != null && session.pointChunks != null) {
            if (!timedOut) {
                return;
            }
            session.pointChunks = null;
        }
        try {
            BedData bedData = readSelectedPoint(player, uuid, timedOut);
            LivePoint live = bedData == null ? new LivePoint(BedStatus.MISSING, null, null)
                    : resolvePoint(player, uuid, bedData);
            if (live.status() == BedStatus.AVAILABLE) {
                teleportToSavedBed(player, uuid, bedData, timedOut);
            } else if (live.status() != BedStatus.UNVERIFIABLE || !requestChunks || session == null
                    || !waitForPointChunks(session, uuid, bedData, timedOut)) {
                handlePointUnavailable(player, live.status(), timedOut);
            }
        } catch (SQLException exception) {
            sendStorageFailure(player, exception);
            handlePointUnavailable(player, BedStatus.UNVERIFIABLE, timedOut);
        }
    }

    private static BedData readSelectedPoint(Player player, String uuid, boolean primary) throws SQLException {
        String respawnWorld = getRespawnWorldName(player);
        if (!plugin.isWorldEnabled(respawnWorld)) {
            return null;
        }
        BedData point = plugin.getPlayerBedStore().readOwnedPoint(player.getUniqueId(), uuid);
        if (point == null || (primary && !point.isPrimary())) {
            return null;
        }
        return canUsePointWorld(point, respawnWorld, plugin.getConfig().getBoolean("link-worlds")) ? point : null;
    }

    private static boolean canUsePointWorld(BedData point, String respawnWorld, boolean linked) {
        String world = point.getBedWorld();
        return plugin.isWorldEnabled(world) && (linked || world.equalsIgnoreCase(respawnWorld));
    }

    private static boolean waitForPointChunks(BedMenuSession session, String uuid, BedData point, boolean timedOut) {
        CompletableFuture<Void> chunks = requestNearbyChunks(point.getBedLocation());
        if (chunks == null) {
            return false;
        }
        session.pointChunks = chunks;
        RespawnMenuHolder view = session.view;
        chunks.orTimeout(5, TimeUnit.SECONDS).whenComplete((ignored, exception) -> {
            Runnable retry = () -> {
                if (!session.isCurrent() || session.pointChunks != chunks) {
                    return;
                }
                session.pointChunks = null;
                if (session.player.isOnline() && session.respawnPhase == RespawnPhase.CHOOSING
                        && (timedOut || session.view == view)) {
                    trySavedPoint(session.player, uuid, timedOut, false);
                }
            };
            if (Bukkit.isPrimaryThread()) {
                retry.run();
            } else if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, retry);
            }
        });
        return true;
    }

    private static void handlePointUnavailable(Player player, BedStatus status, boolean timedOut) {
        if (timedOut) {
            sendPlayerToDefaultRespawn(player, true);
            return;
        }
        if (status == BedStatus.OBSTRUCTED) {
            sendObstructedMessage(player);
        } else if (status == BedStatus.UNVERIFIABLE) {
            player.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
        }
        showListMenu(player, getListPage(player));
    }

    private static void teleportToSavedBed(Player player, String uuid, BedData bedData, boolean timedOut) {
        teleportForRespawn(player, readPendingSpawn(player), () -> {
            try {
                BedData currentPoint = readSelectedPoint(player, uuid, timedOut);
                if (currentPoint != null) {
                    LivePoint live = resolvePoint(player, uuid, currentPoint);
                    if (live.status() == BedStatus.OBSTRUCTED) {
                        sendObstructedMessage(player);
                    }
                    return live.destination();
                }
            } catch (SQLException exception) {
                sendStorageFailure(player, exception);
            }
            return null;
        }, arrived -> {
            if (!arrived) {
                sendPlayerToDefaultRespawn(player, false);
                return;
            }

            if (bedData.usesCooldown() && !plugin.hasSkipCooldownPermission(player)) {
                long cooldownUntil = System.currentTimeMillis() + plugin.getConfig().getLong("bed-cooldown") * 1000L;
                if (!plugin.getPlayerBedStore().updateRespawnCooldown(player.getUniqueId(), uuid, cooldownUntil)) {
                    sendStorageFailure(player);
                }
            }
            if (bedData.isRespawnAnchor()) {
                consumeRespawnAnchorCharge(bedData, uuid);
            }
        });
    }

    private static void sendPlayerToDefaultRespawn(Player player, boolean timedOut) {
        if (timedOut) {
            player.sendActionBar(Component.text(stripColors(plugin.message("respawn-menu-timeout",
                    "Respawn menu timed out. Sending you to spawn."))).color(NamedTextColor.YELLOW));
        }

        recoverPendingRespawn(player);
    }

    static void recoverPendingRespawn(Player player) {
        String encoded = readPendingSpawn(player);
        PendingSpawn pending = PendingSpawn.decode(encoded);
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session != null && session.defaultSpawn != null && !session.defaultSpawn.equals(pending)) {
            pending = session.defaultSpawn;
            encoded = writePendingSpawn(player, pending);
        }
        if (pending == null) {
            PersistentDataContainer data = player.getPersistentDataContainer();
            if (data.has(PluginKeys.spawnLoc())) {
                plugin.getLogger().warning("Discarded a malformed pending spawn for " + player.getUniqueId());
                data.remove(PluginKeys.spawnLoc());
                player.sendMessage(ChatColor.RED + plugin.message("respawn-pending-spawn-invalid",
                        "Your saved recovery destination was invalid and has been cleared."));
            }
            discardRespawnSession(player);
            return;
        }

        Location destination = pending.resolve();
        if (destination == null) {
            handleDefaultRespawnFailure(player);
            player.sendMessage(ChatColor.YELLOW + plugin.message("respawn-pending-world-unavailable",
                    "Your saved spawn world is unavailable. Use /beds or rejoin once it is loaded."));
            return;
        }

        teleportForRespawn(player, encoded, () -> destination, arrived -> {
            if (arrived) {
                // A reload can end a sky session. Finish at the original ground spawn without plugin commands.
                if (plugin.isWorldEnabled(destination.getWorld().getName())) {
                    runCommandOnSpawn(player);
                }
            } else {
                handleDefaultRespawnFailure(player);
                sendRespawnTeleportFailure(player);
            }
        });
    }

    private static void handleDefaultRespawnFailure(Player player) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.getMode() != SessionMode.RESPAWN) {
            return;
        }
        if (session.skyLocation == null) {
            cancelSession(player.getUniqueId());
        } else {
            session.respawnPhase = RespawnPhase.RECOVERY;
            session.cancelAllTasks();
            closeSessionView(session);
        }
    }

    private static void sendRespawnTeleportFailure(Player player) {
        player.sendMessage(ChatColor.RED + plugin.message("respawn-teleport-failed",
                "Could not reach your default spawn. Use /beds or rejoin to try again."));
    }

    private static void teleportForRespawn(Player player, String pendingDestination, Supplier<Location> destination,
            Consumer<Boolean> onCompletion) {
        if (!player.isOnline()) {
            return;
        }
        UUID playerId = player.getUniqueId();
        BedMenuSession session = ACTIVE_SESSIONS.get(playerId);
        if (session == null || session.getMode() != SessionMode.RESPAWN) {
            cancelSession(playerId);
            session = new BedMenuSession(player, SessionMode.RESPAWN, null);
            ACTIVE_SESSIONS.put(playerId, session);
        }
        startRespawnTeleport(session, pendingDestination, destination, onCompletion);
    }

    private static void startRespawnTeleport(BedMenuSession session, String pendingDestination, Supplier<Location> destination,
            Consumer<Boolean> onCompletion) {
        if (session.respawnPhase == RespawnPhase.TELEPORTING) {
            return;
        }
        Player player = session.player;
        session.respawnPhase = RespawnPhase.TELEPORTING;
        session.cancelAllTasks();
        session.scheduleTransition(0L, () -> {
            closeSessionView(session);
            if (!session.isCurrent()) {
                return;
            }
            teleport(player, destination.get()).thenAccept(arrived -> {
                if (!session.isCurrent() || !player.isOnline()
                        || !Objects.equals(pendingDestination, readPendingSpawn(player))) {
                    return;
                }
                if (arrived) {
                    player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                    cancelSession(player.getUniqueId());
                } else {
                    session.respawnPhase = RespawnPhase.RECOVERY;
                }
                onCompletion.accept(arrived);
            });
        });
    }

    private static boolean tryRespawnAtPrimaryBed(Player player) {
        try {
            String uuid = plugin.getPlayerBedStore().readPrimaryPointId(player.getUniqueId());
            if (uuid != null) {
                trySavedPoint(player, uuid, true, true);
                return true;
            }
        } catch (SQLException exception) {
            sendStorageFailure(player, exception);
        }

        return false;
    }

    private static void denyShareInvite(Player receiver, ShareInvite invite) {
        try {
            if (!plugin.getPlayerBedStore().deleteShareInvite(invite.inviteId(), receiver.getUniqueId())) {
                sendInviteUnavailable(receiver, invite);
                return;
            }
        } catch (SQLException exception) {
            sendStorageFailure(receiver, exception);
            return;
        }
        String senderName = getInviteSenderName(invite);
        receiver.sendMessage(ChatColor.YELLOW + inviteModeMessage(invite, "bed-share-invite-denied",
                "Denied {1}'s shared respawn point request.", "bed-transfer-invite-denied",
                "Denied {1}'s transferred respawn point request.").replace("{1}", senderName));
        notifyPlayerOrQueue(invite.senderId(), ChatColor.YELLOW + inviteModeMessage(invite,
                "bed-share-invite-denied-owner", "{1} denied your shared respawn point request.",
                "bed-transfer-invite-denied-owner", "{1} denied your transferred respawn point request.")
                .replace("{1}", getOfflinePlayerName(receiver)));
    }

    public static void sendPendingShareInviteNotifications(Player player) {
        List<ShareInvite> invites = getPendingShareInvites(player);
        if (!invites.isEmpty()) {
            sendShareInviteNotification(player, invites.size());
        }
    }

    private static boolean canSendShareInvite(Player player, boolean transferOwnership) {
        String message = sharingPolicyMessage(transferOwnership);
        if (message != null) {
            player.sendMessage(ChatColor.RED + message);
            return false;
        }
        return true;
    }

    private static String sharingPolicyMessage(boolean transferOwnership) {
        if (!plugin.getConfig().getBoolean("bed-sharing")) {
            return sharingDisabledMessage();
        }
        if (transferOwnership != plugin.getConfig().getBoolean("exclusive-bed")) {
            return plugin.message("bed-sharing-mode-changed",
                    "Sharing and transfer settings have changed. Choose again under the current settings.");
        }
        return null;
    }

    private static void sendSharingDisabled(Player player) {
        player.sendMessage(ChatColor.RED + sharingDisabledMessage());
    }

    private static String sharingDisabledMessage() {
        return plugin.message("bed-sharing-disabled", "Player sharing is currently disabled.");
    }

    private static boolean sendShareInvite(Player owner, OfflinePlayer receiver, String bedUuid,
            boolean transferOwnership) {
        if (!canSendShareInvite(owner, transferOwnership)) {
            return false;
        }
        if (receiver.getUniqueId().equals(owner.getUniqueId()) || !isKnownPlayer(receiver)) {
            owner.sendMessage(ChatColor.RED + plugin.message("player-not-found", "Player not found!"));
            return false;
        }

        var store = plugin.getPlayerBedStore();
        if (store.importLegacyBeds(owner).failed() || store.importLegacyBeds(receiver).failed()) {
            sendLegacyImportFailure(owner);
            return false;
        }

        BedData point;
        String receiverName = getOfflinePlayerName(receiver);
        try {
            point = store.readOwnedPoint(owner.getUniqueId(), bedUuid);
            if (point == null) {
                owner.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                        "You have not registered this bed!"));
                return false;
            }
            BedStatus status = sourceStatus(inspectLoadedRespawnPoint(point, bedUuid).presence());
            if (!status.isPointVerified()) {
                owner.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
                return false;
            }
            if (store.readOwnedPoint(receiver.getUniqueId(), bedUuid) != null) {
                owner.sendMessage(ChatColor.RED + plugin.message("bed-share-invite-target-already-has",
                        "{1} already has this respawn point.").replace("{1}", receiverName));
                return false;
            }
        } catch (SQLException exception) {
            sendStorageFailure(owner, exception);
            return false;
        }

        String ownerName = getOfflinePlayerName(owner);
        long expiresAt = System.currentTimeMillis() + plugin.getShareInviteExpirySeconds() * 1000L;
        ShareInvite invite = store.createShareInvite(owner.getUniqueId(), ownerName,
                receiver.getUniqueId(), receiverName, bedUuid, transferOwnership, expiresAt);
        if (invite == null) {
            owner.sendMessage(ChatColor.RED + sharingModeMessage("bed-share-invite-create-failed",
                    "Could not create that share request.", "bed-transfer-invite-create-failed",
                    "Could not create that transfer request."));
            return false;
        }

        AuditLog.logPlayerShareRequest(owner, receiver, bedUuid, point, invite.transferOwnership());
        owner.sendMessage(ChatColor.YELLOW + inviteModeMessage(invite, "bed-share-invite-sent",
                "Share request sent to {1}. It expires in {2}.", "bed-transfer-invite-sent",
                "Transfer request sent to {1}. It expires in {2}.")
                .replace("{1}", receiverName)
                .replace("{2}", formatRemaining(expiresAt)));

        Player onlineReceiver = receiver.getPlayer();
        if (onlineReceiver != null && onlineReceiver.isOnline()) {
            sendShareInviteNotification(onlineReceiver, getPendingShareInvites(onlineReceiver).size());
        }
        return true;
    }

    private static PlayerBedsData getPlayerBedsData(Player player) {
        return loadPlayerBedsData(player);
    }

    private static boolean isUsableInvite(Player receiver, ShareInvite invite) {
        if (invite == null || invite.isExpired(System.currentTimeMillis())
                || !invite.targetId().equals(receiver.getUniqueId())) {
            sendInviteUnavailable(receiver, invite);
            return false;
        }

        return true;
    }

    private static boolean applyShareInvite(Player receiver, ShareInvite invite) {
        if (!isUsableInvite(receiver, invite) || !canSendShareInvite(receiver, invite.transferOwnership())) {
            return false;
        }
        OfflinePlayer owner = Bukkit.getOfflinePlayer(invite.senderId());
        var store = plugin.getPlayerBedStore();
        if (store.importLegacyBeds(receiver).failed()) {
            sendLegacyImportFailure(receiver);
            return false;
        }

        String ownerName = getInviteSenderName(invite);
        OwnershipChange change;
        try {
            BedData point = store.readOwnedPoint(invite.senderId(), invite.bedUuid());
            if (point == null) {
                sendShareSourceMissing(receiver, invite);
                return false;
            }
            // Verify only this point before entering the ownership transaction, which rechecks its loaded UUID.
            BedStatus status = sourceStatus(inspectRespawnPoint(point, invite.bedUuid()).presence());
            if (!status.isPointVerified()) {
                receiver.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
                return false;
            }
            change = store.acceptShareInvite(invite, receiver.getUniqueId(), ownerName, getMaxNumberOfBeds(receiver));
        } catch (SQLException exception) {
            sendStorageFailure(receiver, exception);
            return false;
        }

        switch (change.status()) {
            case SOURCE_MISSING -> {
                sendShareSourceMissing(receiver, invite);
                return false;
            }
            case POINT_MISSING, POINT_UNVERIFIABLE -> {
                BedStatus status = change.status() == OwnershipStatus.POINT_MISSING
                        ? BedStatus.MISSING : BedStatus.UNVERIFIABLE;
                receiver.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
                return false;
            }
            case RECIPIENT_FULL -> {
                receiver.sendMessage(ChatColor.RED + plugin.message("max-beds-message",
                        "You have reached the maximum amount of saved beds."));
                return false;
            }
            case POLICY_CHANGED -> {
                canSendShareInvite(receiver, invite.transferOwnership());
                return false;
            }
            case ALREADY_OWNED -> {
                receiver.sendMessage(ChatColor.RED + plugin.message("bed-share-invite-already-has",
                        "You already have that respawn point."));
                return false;
            }
            case INVITE_UNAVAILABLE -> {
                sendInviteUnavailable(receiver, invite);
                return false;
            }
            case COMMITTED -> AuditLog.logPlayerShareAccepted(receiver, owner, invite.bedUuid(), change.point(),
                    invite.transferOwnership());
        }
        receiver.sendMessage(ChatColor.YELLOW + inviteModeMessage(invite, "bed-share-invite-accepted",
                "Accepted {1}'s shared respawn point.", "bed-transfer-invite-accepted",
                "Accepted {1}'s transferred respawn point.").replace("{1}", ownerName));
        notifyPlayerOrQueue(invite.senderId(), ChatColor.YELLOW + inviteModeMessage(invite,
                "bed-share-invite-accepted-owner", "{1} accepted your shared respawn point request.",
                "bed-transfer-invite-accepted-owner", "{1} accepted your transferred respawn point request.")
                .replace("{1}", getOfflinePlayerName(receiver)));
        return true;
    }

    private static void sendShareSourceMissing(Player receiver, ShareInvite invite) {
        receiver.sendMessage(ChatColor.RED + inviteModeMessage(invite, "bed-share-invite-unavailable",
                "That shared respawn point is no longer available.", "bed-transfer-invite-unavailable",
                "That transferred respawn point is no longer available."));
    }

    private static void sendInviteUnavailable(Player receiver, ShareInvite invite) {
        receiver.sendMessage(ChatColor.RED + inviteModeMessage(invite, "bed-share-invite-not-found",
                "Share request not found or expired.", "bed-transfer-invite-not-found",
                "Transfer request not found or expired."));
    }

    private static void sendShareInviteNotification(Player receiver, int inviteCount) {
        receiver.sendMessage(ChatColor.YELLOW + sharingModeMessage("bed-share-invite-received",
                "You have {1} pending share requests.", "bed-transfer-invite-received",
                "You have {1} pending transfer requests.")
                .replace("{1}", Integer.toString(inviteCount)));
        if (plugin.getBedrockMenus().isBedrockPlayer(receiver)) {
            receiver.sendMessage(ChatColor.AQUA + plugin.message("beds-requests-command",
                    "Use {1} to review pending requests.").replace("{1}", PENDING_REQUESTS_COMMAND));
            return;
        }
        receiver.sendMessage(Component.text(stripColors(sharingModeMessage("bed-share-invite-actions",
                        "Click here to review Share Requests.", "bed-transfer-invite-actions",
                        "Click here to review Transfer Requests.")))
                .color(NamedTextColor.AQUA)
                .decorate(TextDecoration.UNDERLINED)
                .clickEvent(ClickEvent.runCommand(PENDING_REQUESTS_COMMAND))
                .hoverEvent(HoverEvent.showText(Component.text(stripColors(sharingModeMessage(
                        "bed-share-invite-actions-hover", "Open pending share requests.",
                        "bed-transfer-invite-actions-hover", "Open pending transfer requests.")))
                        .color(NamedTextColor.YELLOW))));
    }

    private static void notifyPlayerOrQueue(UUID playerId, String message) {
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            player.sendMessage(message);
            return;
        }

        plugin.getPlayerBedStore().queuePendingMessage(playerId, message);
    }

    private static String getInviteSenderName(ShareInvite invite) {
        if (invite.senderName() != null && !invite.senderName().isBlank()) {
            return invite.senderName();
        }

        return getOfflinePlayerName(Bukkit.getOfflinePlayer(invite.senderId()));
    }

    private static String sharingModeMessage(String shareKey, String shareFallback, String transferKey,
            String transferFallback) {
        return plugin.sharingModeMessage(shareKey, shareFallback, transferKey, transferFallback);
    }

    private static String inviteModeMessage(ShareInvite invite, String shareKey, String shareFallback,
            String transferKey, String transferFallback) {
        return plugin.sharingModeMessage(isTransferInvite(invite), shareKey, shareFallback, transferKey,
                transferFallback);
    }

    private static boolean isTransferInvite(ShareInvite invite) {
        return invite != null ? invite.transferOwnership() : plugin.usesTransferSharingLanguage();
    }

    private static String transferredByLabel(ShareInvite invite, String playerName) {
        return inviteModeMessage(invite, "bed-shared-by-label", "Shared By: {1}", "bed-transferred-by-label",
                "Transferred By: {1}").replace("{1}", playerName);
    }

    private static List<ShareInvite> getPendingShareInvites(Player player) {
        if (player == null) {
            return List.of();
        }

        return plugin.getPlayerBedStore().getPendingShareInvites(player.getUniqueId());
    }

    private static BedMenuEntry getInviteBedEntry(ShareInvite invite, boolean loadChunks) {
        try {
            BedData point = plugin.getPlayerBedStore().readOwnedPoint(invite.senderId(), invite.bedUuid());
            if (point == null) {
                return null;
            }
            var inspection = loadChunks ? inspectRespawnPoint(point, invite.bedUuid())
                    : inspectLoadedRespawnPoint(point, invite.bedUuid());
            return BedMenuEntry.create(plugin, invite.bedUuid(), point, 1, sourceStatus(inspection.presence()),
                    0L, inspection.blockData());
        } catch (SQLException exception) {
            plugin.getLogger().log(Level.FINE, "Could not read invited respawn point " + invite.bedUuid(), exception);
            return null;
        }
    }

    private static BedStatus sourceStatus(Presence presence) {
        return switch (presence) {
            case PRESENT -> BedStatus.AVAILABLE;
            case ABSENT -> BedStatus.MISSING;
            case UNVERIFIABLE -> BedStatus.UNVERIFIABLE;
        };
    }

    private static List<Map.Entry<String, BedData>> getMenuPoints(Player player) {
        PlayerBedsData playerBedsData = player.getPersistentDataContainer().has(PluginKeys.beds())
                ? getPlayerBedsData(player) : loadPlayerBedsData(player.getUniqueId());
        if (playerBedsData == null || playerBedsData.getPlayerBedData() == null) {
            return List.of();
        }

        HashMap<String, BedData> savedBeds = playerBedsData.getPlayerBedData();
        if (savedBeds.isEmpty()) {
            return List.of();
        }

        List<Map.Entry<String, BedData>> points = new ArrayList<>(savedBeds.entrySet());
        boolean linked = plugin.getConfig().getBoolean("link-worlds");
        String respawnWorld = linked ? null : getRespawnWorldName(player);
        points.removeIf(entry -> !canUsePointWorld(entry.getValue(), respawnWorld, linked));
        points.sort(Comparator.comparing((Map.Entry<String, BedData> entry) -> entry.getValue().isPrimary())
                .reversed()
                .thenComparing(entry -> entry.getValue().getSortKey(), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Map.Entry::getKey));
        return points;
    }

    private static MenuPage getMenuPage(Player player, int requestedPage) {
        List<Map.Entry<String, BedData>> points = getMenuPoints(player);
        int totalPages = Math.max(1, Math.ceilDiv(points.size(), PAGE_SIZE));
        int page = Math.clamp(requestedPage, 0, totalPages - 1);
        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, points.size());
        List<BedMenuEntry> entries = new ArrayList<>();
        for (int index = start; index < end; index++) {
            var entry = points.get(index);
            entries.add(createMenuEntry(player, entry.getKey(), entry.getValue(), index + 1));
        }
        return new MenuPage(page, totalPages, entries);
    }

    private static BedMenuEntry getMenuEntry(Player player, String uuid) {
        List<Map.Entry<String, BedData>> points = getMenuPoints(player);
        for (int index = 0; index < points.size(); index++) {
            var entry = points.get(index);
            if (entry.getKey().equalsIgnoreCase(uuid)) {
                return createMenuEntry(player, entry.getKey(), entry.getValue(), index + 1);
            }
        }
        return null;
    }

    private static BedMenuEntry createMenuEntry(Player player, String uuid, BedData bedData, int index) {
        LivePoint live = resolvePoint(player, uuid, bedData);
        long remainingSeconds = Math.max(0L, (bedData.getBedCooldown() - System.currentTimeMillis() + 999L) / 1000L);
        return BedMenuEntry.create(plugin, uuid, bedData, index, live.status(), remainingSeconds, live.blockData());
    }

    private static LivePoint resolvePoint(Player player, String uuid, BedData bedData) {
        var inspection = inspectLoadedRespawnPoint(bedData, uuid);
        if (inspection.presence() == Presence.UNVERIFIABLE) {
            return new LivePoint(BedStatus.UNVERIFIABLE, null, null);
        }
        if (inspection.presence() == Presence.ABSENT) {
            return new LivePoint(BedStatus.MISSING, null, null);
        }
        BlockData observed = inspection.blockData();
        if (observed instanceof RespawnAnchor anchor) {
            if (!plugin.getConfig().getBoolean("respawn-anchors-enabled")) {
                return new LivePoint(BedStatus.DISABLED, observed, null);
            }
            if (anchor.getCharges() == 0) {
                return new LivePoint(BedStatus.DEPLETED, observed, null);
            }
        } else if (!plugin.hasSkipCooldownPermission(player) && bedData.getBedCooldown() > System.currentTimeMillis()) {
            return new LivePoint(BedStatus.COOLDOWN, observed, null);
        }

        var result = searchLoadedTerrain(bedData.getBedLocation(), bedData.getSpawnLocation());
        if (result.unavailable()) {
            return new LivePoint(BedStatus.UNVERIFIABLE, null, null);
        }
        return new LivePoint(result.location() == null ? BedStatus.OBSTRUCTED : BedStatus.AVAILABLE,
                observed, result.location());
    }

    private static void sendObstructedMessage(Player player) {
        player.sendMessage(ChatColor.RED + plugin.message("respawn-menu-bed-obstructed",
                "Your bed is obstructed. Choose a different registered respawn point."));
    }

    private static List<OfflinePlayer> getShareCandidates(Player player, String bedUuid) throws SQLException {
        Map<UUID, OfflinePlayer> knownPlayers = new HashMap<>();
        Bukkit.getOnlinePlayers().forEach(target -> knownPlayers.put(target.getUniqueId(), target));
        for (OfflinePlayer target : Bukkit.getOfflinePlayers()) {
            if (target != null) {
                knownPlayers.put(target.getUniqueId(), target);
            }
        }

        Set<UUID> existingOwners = plugin.getPlayerBedStore().getOwners(bedUuid);
        List<OfflinePlayer> candidates = new ArrayList<>();
        for (OfflinePlayer target : knownPlayers.values()) {
            if (target == null
                    || target.getUniqueId().equals(player.getUniqueId())
                    || existingOwners.contains(target.getUniqueId())) {
                continue;
            }

            candidates.add(target);
        }
        candidates.sort(PlayerUtils.offlinePlayerListComparator());
        return candidates;
    }

    private static Comparator<ShareInvite> shareInviteSenderComparator() {
        return Comparator.comparing((ShareInvite invite) ->
                        !PlayerUtils.isOnlinePlayer(Bukkit.getOfflinePlayer(invite.senderId())))
                .thenComparing(RespawnMenuHandler::getInviteSenderName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(invite -> invite.senderId().toString())
                .thenComparingLong(ShareInvite::createdAt);
    }

    private static String formatRemaining(long expiresAt) {
        long seconds = Math.max(1L, (expiresAt - System.currentTimeMillis() + 999L) / 1000L);
        if (seconds < 60L) {
            return plugin.message("bed-share-invite-seconds", "{1}s").replace("{1}", Long.toString(seconds));
        }

        long minutes = (seconds + 59L) / 60L;
        return plugin.message("bed-share-invite-minutes", "{1}m").replace("{1}", Long.toString(minutes));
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

    private static List<String> buildBedLore(BedMenuEntry entry, BedMenuSession session) {
        List<String> lore = new ArrayList<>();
        boolean hasMetadata = RespawnPointMenuLore.appendMetadataLore(lore, plugin, entry, true);
        if (hasMetadata) {
            lore.add("");
        }

        if (session.getMode() == SessionMode.RESPAWN) {
            if (session.deathLocation != null) {
                lore.add(RespawnPointMenuLore.deathDistanceLine(plugin, entry, session.deathLocation));
            }
            switch (entry.status()) {
                case AVAILABLE -> lore.add(ChatColor.YELLOW
                        + plugin.message("respawn-menu-click-respawn", "Left-click to respawn here."));
                case COOLDOWN -> lore.add(ChatColor.RED
                        + plugin.message("respawn-menu-bed-cooldown", "Available in {1}s.")
                                .replace("{1}", Long.toString(entry.remainingCooldownSeconds())));
                case DEPLETED -> lore.add(ChatColor.RED
                        + plugin.message("respawn-anchor-depleted", "This respawn anchor has no charges."));
                case DISABLED -> lore.add(ChatColor.RED
                        + plugin.message("respawn-anchor-disabled", "Respawn anchors are disabled in config."));
                case MISSING, UNVERIFIABLE -> lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
                case OBSTRUCTED -> lore.add(ChatColor.RED + plugin.message("respawn-menu-bed-obstructed",
                        "Your bed is obstructed. Choose a different registered respawn point."));
            }
        } else {
            switch (entry.status()) {
                case AVAILABLE -> lore.add(ChatColor.YELLOW
                        + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                case COOLDOWN -> {
                    lore.add(ChatColor.GOLD
                            + plugin.message("respawn-menu-bed-cooldown", "Available in {1}s.")
                                    .replace("{1}", Long.toString(entry.remainingCooldownSeconds())));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
                case DEPLETED -> {
                    lore.add(ChatColor.RED
                            + plugin.message("respawn-anchor-depleted", "This respawn anchor has no charges."));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
                case DISABLED -> {
                    lore.add(ChatColor.RED
                            + plugin.message("respawn-anchor-disabled", "Respawn anchors are disabled in config."));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
                case MISSING, UNVERIFIABLE -> {
                    lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
                case OBSTRUCTED -> {
                    lore.add(ChatColor.RED + plugin.message("respawn-menu-bed-obstructed",
                            "Your bed is obstructed. Choose a different registered respawn point."));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
            }
        }

        return lore;
    }

    private static boolean hasDynamicEntries(List<BedMenuEntry> entries) {
        for (BedMenuEntry entry : entries) {
            if (entry.hasDynamicDisplay()) {
                return true;
            }
        }
        return false;
    }

    private static void handleEmptyMenu(Player player, SessionMode mode) {
        if (mode == SessionMode.RESPAWN) {
            sendPlayerToDefaultRespawn(player, false);
            return;
        }

        if (!getPendingShareInvites(player).isEmpty()) {
            showShareInviteListMenu(player, 0);
            return;
        }

        cancelSession(player.getUniqueId());
        player.closeInventory();
        player.sendMessage(ChatColor.YELLOW + plugin.message("no-beds-saved", "You have no saved beds."));
    }

    private static boolean hasMenuChoices(BedMenuSession session, MenuPage page) {
        return !page.entries().isEmpty() && (session.getMode() == SessionMode.MANAGE || page.totalPages() > 1
                || page.entries().stream().anyMatch(entry -> entry.status() == BedStatus.AVAILABLE
                        || entry.status() == BedStatus.UNVERIFIABLE));
    }

    private static void scheduleRespawnTimeout(Player player, BedMenuSession session) {
        long seconds = plugin.getConfig().getLong("respawn-menu-timeout-seconds");
        long ticks = seconds <= 0L ? 1L : Math.min(seconds, (Long.MAX_VALUE / 20L) - 1L) * 20L;
        session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (session.isCurrent() && session.respawnPhase == RespawnPhase.CHOOSING) {
                if (!player.isOnline()) {
                    cancelSession(player.getUniqueId());
                } else if (!tryRespawnAtPrimaryBed(player)) {
                    sendPlayerToDefaultRespawn(player, true);
                }
            }
        }, ticks);
    }

    private static void syncRefreshTask(BedMenuSession session, boolean hasDynamicEntries) {
        if (!hasDynamicEntries) {
            session.cancelRefreshTask();
            return;
        }
        if (session.refreshTask == null) {
            session.refreshTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> refreshOpenMenu(session), 20L, 20L);
        }
    }

    private static void refreshOpenMenu(BedMenuSession session) {
        Player player = session.player;
        RespawnMenuHolder holder = session.view;
        if (!session.isCurrent() || !isOpenInventory(player, holder)) {
            return;
        }
        if (holder.getViewType() != RespawnMenuHolder.ViewType.RESPAWN_LIST
                && holder.getViewType() != RespawnMenuHolder.ViewType.MANAGE_LIST) {
            return;
        }

        MenuPage page = getMenuPage(player, holder.getPage());
        if (!hasMenuChoices(session, page)) {
            handleEmptyMenu(player, session.getMode());
            return;
        }

        if (page.index() != holder.getPage()) {
            showListMenu(player, session, page, false);
            return;
        }

        renderListMenu(holder.getInventory(), page, session);
        syncRefreshTask(session, hasDynamicEntries(page.entries()));
    }

    public static void refreshWorldPolicyViews() {
        for (BedMenuSession session : List.copyOf(ACTIVE_SESSIONS.values())) {
            if (!session.player.isOnline() || session.view == null
                    || (session.getMode() == SessionMode.RESPAWN && session.respawnPhase != RespawnPhase.CHOOSING)) {
                continue;
            }
            switch (session.view.getViewType()) {
                case RESPAWN_LIST, MANAGE_LIST -> showListMenu(session.player, session.getListPage());
                default -> { }
            }
        }
    }

    private static int getListPage(Player player) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        return session == null ? 0 : session.getListPage();
    }

    private static void cancelSession(UUID playerId) {
        BedMenuSession session = ACTIVE_SESSIONS.remove(playerId);
        if (session != null) {
            disposeSession(session);
        }
    }

    private static void disposeSession(BedMenuSession session) {
        session.cancelAllTasks();
        try {
            closeSessionView(session);
        } finally {
            if (session.getMode() == SessionMode.RESPAWN) {
                undoPropPlayer(session.player);
            }
        }
    }

    private static void closeSessionView(BedMenuSession session) {
        RespawnMenuHolder holder = session.view;
        session.view = null;
        plugin.getBedrockMenus().close(session.player.getUniqueId(), session);
        if (isOpenInventory(session.player, holder)) {
            session.player.closeInventory();
        }
    }

    public static void shutdown() {
        List<BedMenuSession> sessions = List.copyOf(ACTIVE_SESSIONS.values());
        ACTIVE_SESSIONS.clear();
        for (BedMenuSession session : sessions) {
            Player player = session.player;
            try {
                disposeSession(session);
                if (session.skyLocation != null && player.isOnline() && !player.isDead()
                        && stillAtSkyLocation(player.getLocation(), session.skyLocation)) {
                    // The scheduler cannot finish an asynchronous recovery during disable.
                    Location destination = session.defaultSpawn.resolve();
                    if (destination != null && player.teleport(destination)) {
                        player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                    }
                }
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Could not finish respawn cleanup for " + player.getName(), exception);
            }
        }
    }

    private static boolean stillAtSkyLocation(Location current, Location skyLocation) {
        return Objects.equals(current.getWorld(), skyLocation.getWorld()) && current.distanceSquared(skyLocation) < 1.0;
    }

    private static String stripColors(String value) {
        String stripped = ChatColor.stripColor(value);
        return stripped == null ? value : stripped;
    }

    private enum SessionMode {
        RESPAWN,
        MANAGE
    }

    private record MenuPage(int index, int totalPages, List<BedMenuEntry> entries) {
    }

    private record LivePoint(BedStatus status, BlockData blockData, Location destination) {
    }

    private enum RespawnPhase {
        AWAITING_POST_RESPAWN,
        WAITING_TO_OPEN,
        CHOOSING,
        TELEPORTING,
        RECOVERY
    }

    private static final class BedMenuSession {
        private final Player player;
        private final SessionMode mode;
        private final Location deathLocation;
        private RespawnPhase respawnPhase;
        private boolean offerSelection;
        private long openDelayTicks;
        private PendingSpawn defaultSpawn;
        private Location requestedSkyLocation;
        private Location skyLocation;
        private RespawnMenuHolder view;
        private BukkitTask transitionTask;
        private BukkitTask timeoutTask;
        private BukkitTask refreshTask;
        private CompletableFuture<Void> pointChunks;
        private int listPage = 0;

        private BedMenuSession(Player player, SessionMode mode, Location deathLocation) {
            this.player = player;
            this.mode = mode;
            this.deathLocation = deathLocation;
        }

        public SessionMode getMode() {
            return mode;
        }

        public int getListPage() {
            return listPage;
        }

        public void setListPage(int listPage) {
            this.listPage = listPage;
        }

        private boolean isCurrent() {
            return ACTIVE_SESSIONS.get(player.getUniqueId()) == this;
        }

        private boolean canUseView(Player viewer, RespawnMenuHolder holder) {
            return player == viewer && isCurrent() && view == holder
                    && (mode == SessionMode.MANAGE || respawnPhase == RespawnPhase.CHOOSING);
        }

        private void scheduleTransition(long delayTicks, Runnable action) {
            if (!isCurrent()) {
                return;
            }
            cancelTransition();
            transitionTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                transitionTask = null;
                if (isCurrent()) {
                    if (player.isOnline()) {
                        action.run();
                    } else {
                        cancelSession(player.getUniqueId());
                    }
                }
            }, delayTicks);
        }

        private void cancelTransition() {
            if (transitionTask != null) {
                transitionTask.cancel();
                transitionTask = null;
            }
        }

        public void cancelRefreshTask() {
            if (refreshTask != null) {
                refreshTask.cancel();
                refreshTask = null;
            }
        }

        public void cancelAllTasks() {
            cancelTransition();
            pointChunks = null;
            if (timeoutTask != null) {
                timeoutTask.cancel();
                timeoutTask = null;
            }
            cancelRefreshTask();
        }
    }
}
