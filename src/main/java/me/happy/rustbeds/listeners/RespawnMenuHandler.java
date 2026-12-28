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
import me.happy.rustbeds.utils.BedBlockStore.StrawBedUses;
import me.happy.rustbeds.utils.BedsUtils.Presence;
import me.happy.rustbeds.utils.PendingSpawn;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipChange;
import me.happy.rustbeds.utils.PlayerBedStore.OwnershipStatus;
import me.happy.rustbeds.utils.PlayerUtils;
import me.happy.rustbeds.utils.PluginKeys;
import me.happy.rustbeds.utils.StrawBeds.Reservation;
import me.happy.rustbeds.utils.TeleportUtils;
import me.happy.rustbeds.utils.TeleportUtils.Outcome;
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
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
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
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.logging.Level;

import static me.happy.rustbeds.gui.MenuItems.createActionItem;
import static me.happy.rustbeds.gui.MenuItems.createControlItem;
import static me.happy.rustbeds.gui.MenuItems.fillBottomRow;
import static me.happy.rustbeds.gui.MenuItems.fillInventory;
import static me.happy.rustbeds.utils.BedsUtils.consumeRespawnAnchorCharge;
import static me.happy.rustbeds.utils.BedsUtils.getRegistrationLimit;
import static me.happy.rustbeds.utils.BedsUtils.inspectLoadedRespawnPoint;
import static me.happy.rustbeds.utils.BedsUtils.releasePointChunkHolds;
import static me.happy.rustbeds.utils.BedsUtils.removePlayerBed;
import static me.happy.rustbeds.utils.BedsUtils.waitForPointPresence;
import static me.happy.rustbeds.utils.PlayerUtils.getOfflinePlayerName;
import static me.happy.rustbeds.utils.PlayerUtils.getRespawnWorldName;
import static me.happy.rustbeds.utils.PlayerUtils.isKnownPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.loadPlayerBedsData;
import static me.happy.rustbeds.utils.PlayerUtils.readPendingSpawn;
import static me.happy.rustbeds.utils.PlayerUtils.sendLegacyImportFailure;
import static me.happy.rustbeds.utils.PlayerUtils.sendStorageFailure;
import static me.happy.rustbeds.utils.PlayerUtils.setPropPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.undoPropPlayer;
import static me.happy.rustbeds.utils.PlayerUtils.writePendingSpawn;
import static me.happy.rustbeds.utils.RespawnSafetyUtils.holdSelectedTerrain;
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
        if (session != null && session.player == player && session.getMode() == SessionMode.RESPAWN) {
            if (session.respawnPhase == RespawnPhase.CHOOSING) {
                session.scheduleTransition(0L, () -> showListMenu(player, session.getListPage()));
            } else if (session.respawnPhase == RespawnPhase.RECOVERY) {
                recoverPendingRespawn(player);
            } else if (session.respawnPhase == RespawnPhase.TELEPORTING) {
                sendRespawnTeleportPending(player);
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
        if (session != null && session.player == player && session.getMode() == SessionMode.RESPAWN) {
            cancelSession(player.getUniqueId());
        }
    }

    static Location beginRespawnMenu(Player player, Location defaultRespawn, long openDelayTicks, boolean skyRequested,
            Location deathLocation, boolean endReturn) {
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
        if (endReturn) {
            session.awaitingEndReturn = true;
            // A cancelled portal transfer fires neither a world change nor a post-respawn event.
            session.scheduleTransition(1L, () -> {
                if (session.awaitingEndReturn) {
                    player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                    discardRespawnSession(player);
                }
            });
        }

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
        if (session.protectedWorld == null) {
            session.protectedWorld = player.getWorld();
            setPropPlayer(player);
        }
        if (!session.isCurrent()) {
            return;
        }
        session.respawnPhase = RespawnPhase.CHOOSING;
        showListMenu(player, 0);
    }

    private static void startChoiceTimer(Player player, BedMenuSession session) {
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
        session.runGuarded(() -> prepareMenu(session, event.getRespawnLocation().clone()));
    }

    private static void prepareMenu(BedMenuSession session, Location postRespawnLocation) {
        Player player = session.player;
        session.awaitingEndReturn = false;
        session.respawnPhase = RespawnPhase.WAITING_TO_OPEN;
        if (session.requestedSkyLocation != null && stillAtSkyLocation(postRespawnLocation, session.requestedSkyLocation)) {
            // The confirmed sky location is a staging point. Recovery still uses the original ground destination.
            session.skyLocation = postRespawnLocation;
            session.protectedWorld = postRespawnLocation.getWorld();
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
                if (!TeleportUtils.isInFlight(player)) {
                    player.teleport(postRespawnLocation);
                }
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

        if (!stillAtSkyLocation(event.getFrom(), session.skyLocation)) {
            // A provider can move the player before it delivers its result.
            releaseRespawnProtectionIfSafe(session);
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
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        session.selection++;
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

    // Paper can report timed immunity through both getters. Never copy it into player NBT.
    private static BedMenuSession protection(Player player) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        return session != null && session.player == player && session.protectedWorld != null ? session : null;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRespawnDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player && protection(player) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRespawnTarget(EntityTargetLivingEntityEvent event) {
        if (event.getTarget() instanceof Player player && protection(player) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onModeChange(PlayerGameModeChangeEvent event) {
        Player player = event.getPlayer();
        BedMenuSession session = protection(player);
        if (session != null) {
            // Let the new mode set flight. Retain the sky hold until the ground move completes.
            player.getPersistentDataContainer().remove(PluginKeys.allowFly());
            player.getPersistentDataContainer().remove(PluginKeys.respawnMenuFlying());
            releaseRespawnProtectionIfSafe(session);
            if (session.respawnPhase != RespawnPhase.TELEPORTING) {
                session.runGuarded(() -> recoverPendingRespawn(player));
            }
        }
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        // Paper can complete a return through the End portal without PlayerPostRespawnEvent.
        BedMenuSession pending = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (pending != null && pending.player == player && pending.awaitingEndReturn
                && event.getFrom().getEnvironment() == World.Environment.THE_END) {
            pending.runGuarded(() -> prepareMenu(pending, player.getLocation()));
            return;
        }
        BedMenuSession session = protection(player);
        if (session != null && session.protectedWorld != player.getWorld()) {
            if (session.respawnPhase == RespawnPhase.TELEPORTING) {
                releaseRespawnProtectionIfSafe(session);
            } else {
                player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                discardRespawnSession(player);
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        TeleportUtils.forget(player);
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session != null && session.player != player) {
            return;
        }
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

        switch (slot) {
            case ACTION_BACK_SLOT -> openManageMenu(player, holder.getPage());
            case ACTION_RENAME_SLOT -> {
                BedMenuEntry entry = getMenuEntry(player, bedUuid);
                if (entry == null) {
                    openManageMenu(player, holder.getPage());
                    return;
                }
                cancelSession(player.getUniqueId());
                BedMenuInputListener.beginRenamePrompt(player, bedUuid, holder.getPage(), entry.displayName());
            }
            case ACTION_PRIMARY_SLOT -> {
                Runnable makePrimary = () -> setPrimaryFromMenu(player, bedUuid, holder.getPage());
                if (!waitForManagedPoint(player, holder, player.getUniqueId(), bedUuid, makePrimary)) {
                    makePrimary.run();
                }
            }
            case ACTION_SHARE_SLOT -> {
                if (!plugin.getConfig().getBoolean("bed-sharing")) {
                    sendSharingDisabled(player);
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
                Runnable send = () -> {
                    if (sendShareInvite(player, receiver, bedUuid, holder.transfersOwnership())) {
                        openManageMenu(player, getListPage(player));
                    } else {
                        showManageActionMenu(player, getListPage(player), bedUuid);
                    }
                };
                if (!targetId.equals(player.getUniqueId()) && isKnownPlayer(receiver)
                        && waitForManagedPoint(player, holder, player.getUniqueId(), bedUuid, send)) {
                    return;
                }
                send.run();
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
                if (!isUsableInvite(player, invite) || !canSendShareInvite(player, invite.transferOwnership())) {
                    showShareInviteListMenu(player, holder.getPage());
                    return;
                }
                Runnable accept = () -> {
                    ShareInvite current = plugin.getPlayerBedStore().getShareInvite(inviteId);
                    if (invite.equals(current)) {
                        applyShareInvite(player, current);
                    } else {
                        sendInviteUnavailable(player, invite);
                    }
                    showShareInviteListMenu(player, holder.getPage());
                };
                if (!waitForManagedPoint(player, holder, invite.senderId(), invite.bedUuid(), accept)) {
                    accept.run();
                }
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

    private static boolean waitForManagedPoint(Player player, RespawnMenuHolder holder, UUID owner, String bedUuid,
            Runnable retry) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || !session.canUseView(player, holder)) {
            return false;
        }
        long selection = session.selection;
        var menus = plugin.getBedrockMenus();
        boolean bedrock = menus.isCurrentResponse(player, holder);
        var javaView = bedrock ? null : player.getOpenInventory();
        try {
            BedData point = plugin.getPlayerBedStore().readOwnedPoint(owner, bedUuid);
            return point != null && waitForPointPresence(point,
                    () -> session.canUseView(player, holder) && session.selection == selection
                            && (bedrock ? menus.isCurrentResponse(player, holder)
                                    : player.getOpenInventory() == javaView && isOpenInventory(player, holder)),
                    retry);
        } catch (SQLException exception) {
            // The final action reports storage failures through the usual path.
            return false;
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

        return showListMenu(player, session, getMenuPage(player, requestedPage, session.getMode() == SessionMode.MANAGE),
                details);
    }

    private static boolean showListMenu(Player player, BedMenuSession session, MenuPage page, boolean details) {
        boolean manage = session.getMode() == SessionMode.MANAGE;
        if (waitForMenuDisplays(session, page.entries(), () -> {
            if (manage) {
                observeManagedWear(player, page.entries(), true);
            }
            renderPointList(player, session, page, details);
        })) {
            if (!manage && session.view == null && session.timeoutTask == null && session.isCurrent()
                    && session.respawnPhase == RespawnPhase.CHOOSING) {
                // A replaced view or config can invalidate the first render. Never leave the player held indefinitely.
                session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                    if (session.isCurrent() && session.view == null && session.respawnPhase == RespawnPhase.CHOOSING) {
                        sendPlayerToDefaultRespawn(player, false);
                    }
                }, 120L);
            }
            return true;
        }
        if (manage) {
            observeManagedWear(player, page.entries(), false);
        }
        return renderPointList(player, session, page, details);
    }

    private static boolean renderPointList(Player player, BedMenuSession session, MenuPage page, boolean details) {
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

        var rows = new RenderedListRow[PAGE_SIZE];
        renderListMenu(inventory, page, session, rows);
        session.setListPage(page.index());
        boolean firstChoice = session.getMode() == SessionMode.RESPAWN && session.view == null;
        boolean shown = presentMenu(player, holder, title, INFO_SLOT,
                slot -> slot < page.entries().size() ? page.entries().get(slot) : null,
                details, showDetails -> showListMenu(player, page.index(), showDetails));
        if (shown && firstChoice) {
            if (session.timeoutTask != null) {
                session.timeoutTask.cancel();
            }
            startChoiceTimer(player, session);
        }
        if (shown && isOpenInventory(player, holder)) {
            // The new page already has live observations. Refresh one interval after it was rendered.
            session.cancelRefreshTask();
            if (hasDynamicEntries(page.entries())) {
                session.renderedRows = rows;
                session.refreshTask = Bukkit.getScheduler().runTaskTimer(plugin, () -> refreshOpenMenu(session),
                        20L, 20L);
            }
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

        var entries = new ArrayList<>(List.of(entry));
        if (!waitForMenuDisplays(session, entries, () -> {
            observeManagedWear(player, entries, true);
            renderManageActions(player, session, listPage, entries.getFirst(), details);
        })) {
            renderManageActions(player, session, listPage, observeManagedWear(player, entry, false), details);
        }
    }

    private static void renderManageActions(Player player, BedMenuSession session, int listPage, BedMenuEntry entry,
            boolean details) {
        session.setListPage(listPage);
        session.cancelRefreshTask();

        RespawnMenuHolder holder = new RespawnMenuHolder(player.getUniqueId(), RespawnMenuHolder.ViewType.ACTIONS,
                listPage, entry.uuid());
        String title = plugin.message("bed-actions-title", "Manage bed");
        Inventory inventory = MenuItems.createInventory(holder, ACTION_SIZE, title);
        holder.setInventory(inventory);

        renderActionMenu(inventory, entry);
        presentMenu(player, holder, title, ACTION_PREVIEW_SLOT,
                slot -> slot == ACTION_PREVIEW_SLOT ? entry : null,
                details, showDetails -> showManageActionMenu(player, listPage, entry.uuid(), showDetails));
    }

    private static boolean waitForMenuDisplays(BedMenuSession session, List<BedMenuEntry> entries, Runnable render) {
        long request = ++session.displayRequest;
        boolean checkLanding = session.getMode() == SessionMode.RESPAWN;
        if (entries.stream().noneMatch(entry -> entry.status() == BedStatus.UNLOADED
                && (checkLanding || entry.liveMaterial() == null))) {
            return false;
        }

        Player player = session.player;
        var inventory = player.getOpenInventory();
        var holder = session.view;
        long selection = session.selection;
        var sameForm = plugin.getBedrockMenus().captureView(player);
        var config = plugin.getConfig();
        BooleanSupplier current = () -> session.displayRequest == request && session.selection == selection
                && session.canUseView(player, holder)
                && player.getOpenInventory() == inventory && sameForm.getAsBoolean() && plugin.getConfig() == config;
        return BedMenuEntry.waitForVisiblePoints(entries, checkLanding, current, entry -> {
            if (entry.bedData().isStrawBed() && session.getMode() == SessionMode.MANAGE) {
                // Management reads all Straw Bed balances together immediately before rendering.
                return entry;
            }
            LivePoint live = resolvePoint(player, entry.uuid(), entry.bedData());
            return entry.withObservation(live.status(), remainingCooldownSeconds(entry.bedData()),
                    live.blockData(), live.strawUses());
        }, render);
    }

    private static void showShareMenu(Player player, String bedUuid, int requestedPage) {
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (session == null || session.getMode() != SessionMode.MANAGE) {
            openManageMenu(player, 0);
            return;
        }

        List<OfflinePlayer> candidates;
        try {
            if (readSelectedPoint(player, bedUuid, false) == null) {
                openManageMenu(player, session.getListPage());
                return;
            }
            candidates = PlayerUtils.getKnownPlayerTargets(player.getUniqueId(), bedUuid);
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
        presentMenu(player, holder, title, INFO_SLOT);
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

        BedMenuEntry entry = getInviteBedEntry(invite);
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
        Delivery delivery = plugin.getBedrockMenus().open(player, inventory, title, informationSlot, holder, pointAtSlot,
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

    private static void renderListMenu(Inventory inventory, MenuPage menuPage, BedMenuSession session,
            RenderedListRow[] rows) {
        ItemStack[] contents = new ItemStack[LIST_SIZE];
        Arrays.fill(contents, PAGE_SIZE, LIST_SIZE,
                createControlItem(Material.BLACK_STAINED_GLASS_PANE, ChatColor.DARK_GRAY + " ", List.of()));

        int page = menuPage.index();
        int totalPages = menuPage.totalPages();
        for (int slot = 0; slot < menuPage.entries().size(); slot++) {
            var entry = menuPage.entries().get(slot);
            var previous = rows[slot];
            if (previous != null
                    && entry.status() == BedStatus.UNLOADED && entry.liveMaterial() == null) {
                var observation = previous.entry();
                if (entry.uuid().equals(observation.uuid())
                        && entry.bedData().getBedWorld().equals(observation.bedData().getBedWorld())
                        && entry.bedData().getBedCoords().equals(observation.bedData().getBedCoords())) {
                    // Keep this view's last observation until Paper has the block loaded again.
                    entry = new BedMenuEntry(entry.uuid(), entry.bedData(), entry.displayName(), entry.status(),
                            entry.remainingCooldownSeconds(), observation.liveMaterial(), observation.currentCharges(),
                            observation.maxCharges(), entry.strawUses());
                }
            }
            Material material = session.getMode() == SessionMode.MANAGE
                    ? entry.managementMaterial() : entry.displayMaterial();
            var display = new ListRowDisplay(material, entry.displayAmount(), entry.displayName(),
                    buildBedLore(entry, session), entry.uuid(), entry.status());
            if (rows[slot] == null || !display.equals(rows[slot].display())) {
                rows[slot] = new RenderedListRow(entry, display, createBedListItem(display));
            }
            contents[slot] = rows[slot].item();
        }
        Arrays.fill(rows, menuPage.entries().size(), PAGE_SIZE, null);

        if (page > 0) {
            contents[PREVIOUS_PAGE_SLOT] = createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-previous", "Previous page"), List.of());
        }

        if (session.getMode() == SessionMode.RESPAWN) {
            contents[INFO_SLOT] = createControlItem(Material.COMPASS,
                    ChatColor.GOLD + plugin.message("respawn-menu-page", "Page {1}/{2}")
                            .replace("{1}", Integer.toString(page + 1))
                            .replace("{2}", Integer.toString(totalPages)),
                    List.of(ChatColor.GRAY + plugin.message("respawn-menu-prompt", "Choose a respawn bed")));
            contents[PRIMARY_ACTION_SLOT] = createControlItem(Material.GRASS_BLOCK,
                    ChatColor.YELLOW + plugin.message("respawn-menu-spawn", "Respawn at spawn"),
                    List.of(ChatColor.GRAY + plugin.message("respawn-menu-spawn-lore",
                            "Leave this menu and use the normal respawn point.")));
            contents[CLOSE_SLOT] = createControlItem(Material.BARRIER,
                    ChatColor.RED + plugin.message("respawn-menu-close", "Close menu"),
                    List.of(ChatColor.GRAY + plugin.message("respawn-menu-close-lore",
                            "Close now and default to your normal respawn point.")));
        } else {
            contents[INFO_SLOT] = createControlItem(Material.BOOK,
                    ChatColor.GOLD + plugin.message("manage-menu-page", "Beds {1}/{2}")
                            .replace("{1}", Integer.toString(page + 1))
                            .replace("{2}", Integer.toString(totalPages)),
                    List.of(ChatColor.GRAY + sharingModeMessage("manage-menu-prompt",
                            "Click a bed to rename, remove, or share it.", "manage-menu-prompt-transfer",
                            "Click a bed to rename, remove, or transfer it.")));
            contents[PRIMARY_ACTION_SLOT] = createControlItem(Material.BARRIER,
                    ChatColor.RED + plugin.message("manage-menu-close", "Close menu"),
                    List.of(ChatColor.GRAY + plugin.message("manage-menu-close-lore",
                            "Close the beds management menu.")));
            List<ShareInvite> invites = getPendingShareInvites(Bukkit.getPlayer(
                    ((RespawnMenuHolder) inventory.getHolder()).getPlayerId()));
            if (!invites.isEmpty()) {
                contents[CLOSE_SLOT] = createShareInvitesButton(invites.size());
            }
        }

        if (page < totalPages - 1) {
            contents[NEXT_PAGE_SLOT] = createControlItem(Material.ARROW,
                    ChatColor.YELLOW + plugin.message("respawn-menu-next", "Next page"), List.of());
        }

        for (int slot = 0; slot < contents.length; slot++) {
            if (!Objects.equals(contents[slot], inventory.getItem(slot))) {
                inventory.setItem(slot, contents[slot]);
            }
        }
    }

    private static void renderActionMenu(Inventory inventory, BedMenuEntry entry) {
        fillInventory(inventory, Material.GRAY_STAINED_GLASS_PANE, ChatColor.DARK_GRAY + " ");

        inventory.setItem(ACTION_PREVIEW_SLOT, createBedPreviewItem(entry));
        inventory.setItem(ACTION_RENAME_SLOT, createActionItem(Material.NAME_TAG, true,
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
            var target = candidates.get(startIndex + slot);
            plugin.getMenuHeads().setHead(inventory, slot, target.getUniqueId(), createPlayerItem(target));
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
            var invite = invites.get(startIndex + slot);
            plugin.getMenuHeads().setHead(inventory, slot, invite.senderId(), createShareInviteItem(invite));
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
        if (blockedReason == null && (entry == null || !entry.canVerifyPoint())) {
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

    private static ItemStack createBedListItem(ListRowDisplay display) {
        ItemStack item = new ItemStack(display.material(), display.amount());
        ItemMeta meta = item.getItemMeta();

        MenuItems.setName(meta, switch (display.status()) {
            case AVAILABLE -> ChatColor.GREEN + display.name();
            case COOLDOWN -> ChatColor.GOLD + display.name();
            case UNLOADED -> ChatColor.WHITE + display.name();
            case DEPLETED, DISABLED, MISSING, UNVERIFIABLE, OBSTRUCTED -> ChatColor.RED + display.name();
        });
        MenuItems.setLore(meta, display.lore());

        PersistentDataContainer data = meta.getPersistentDataContainer();
        data.set(PluginKeys.uuid(), PersistentDataType.STRING, display.uuid());
        data.set(PluginKeys.menuStatus(), PersistentDataType.STRING, display.status().name());

        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createBedPreviewItem(BedMenuEntry entry) {
        ItemStack item = new ItemStack(entry.managementMaterial(), entry.displayAmount());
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
            case DEPLETED -> lore.add(ChatColor.RED + depletedPointMessage(entry.bedData()));
            case DISABLED -> lore.add(ChatColor.RED + disabledPointMessage(entry.bedData()));
            case UNLOADED -> lore.add(unloadedPointLore());
            case MISSING, UNVERIFIABLE -> lore.add(ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
            case OBSTRUCTED -> lore.add(ChatColor.RED + plugin.message("respawn-menu-bed-obstructed",
                    "Your bed is obstructed. Choose a different registered respawn point."));
        }
        MenuItems.setLore(meta, lore);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createPrimaryActionItem(BedMenuEntry entry) {
        if (!entry.canVerifyPoint() || isPointDisabled(entry.bedData())
                || (entry.bedData().isStrawBed() && entry.status() == BedStatus.DEPLETED)) {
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

    private static boolean isPointDisabled(BedData point) {
        return (point.isRespawnAnchor() && !plugin.getConfig().getBoolean("respawn-anchors-enabled"))
                || (point.isStrawBed() && !plugin.getConfig().getBoolean("straw-beds.enabled"));
    }

    private static String disabledPointMessage(BedData point) {
        return point.isStrawBed()
                ? plugin.message("straw-bed-disabled", "Straw Bed respawns are disabled in config.")
                : plugin.message("respawn-anchor-disabled", "Respawn anchors are disabled in config.");
    }

    private static ItemStack createShareActionItem(BedMenuEntry entry) {
        if (!entry.canVerifyPoint()) {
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
        ItemStack item = new ItemStack(Material.PLAYER_HEAD, 1);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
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
        Material material = entry == null || entry.liveMaterial() == null ? Material.BARRIER : entry.liveMaterial();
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
            RespawnPointMenuLore.appendStrawUsesLore(lore, plugin, entry);
        }
        MenuItems.setLore(meta, lore);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static void setPrimaryFromMenu(Player player, String uuid, int page) {
        try {
            BedData point = readSelectedPoint(player, uuid, false);
            if (point == null || point.isPrimary() || isPointDisabled(point)) {
                return;
            }
            if (point.isStrawBed()) {
                var uses = plugin.getPlayerBedStore().readStrawBedUses(uuid);
                if (uses == null || uses.respawn() == 0) {
                    return;
                }
            }
            BedStatus status = sourceStatus(inspectLoadedRespawnPoint(point, uuid).presence());
            if (!status.isPointVerified()) {
                player.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
                return;
            }
            if (!setPrimaryBed(player, uuid)) {
                openManageMenu(player, page);
                return;
            }
        } catch (SQLException exception) {
            sendStorageFailure(player, exception);
            return;
        }
        player.sendMessage(ChatColor.YELLOW + plugin.message("bed-primary-set-successfully-message",
                "Primary bed set successfully!"));
        showManageActionMenu(player, page, uuid);
    }

    private static boolean setPrimaryBed(Player player, String uuid) {
        try {
            return plugin.getPlayerBedStore().setPrimaryPoint(player.getUniqueId(), uuid);
        } catch (SQLException exception) {
            sendStorageFailure(player, exception);
            return false;
        }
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
                holdSelectedTerrain(bedData.getBedLocation());
                teleportToSavedBed(player, uuid, bedData, timedOut);
            } else if (live.status() != BedStatus.UNLOADED || !requestChunks || session == null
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
                if (session.player.isConnected() && session.respawnPhase == RespawnPhase.CHOOSING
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
        } else if (status == BedStatus.UNLOADED || status == BedStatus.UNVERIFIABLE) {
            player.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
        }
        showListMenu(player, getListPage(player));
    }

    private static void teleportToSavedBed(Player player, String uuid, BedData bedData, boolean timedOut) {
        teleportForRespawn(player, readPendingSpawn(player), session -> {
            try {
                BedData currentPoint = readSelectedPoint(player, uuid, timedOut);
                if (currentPoint != null) {
                    LivePoint live = resolvePoint(player, uuid, currentPoint);
                    if (live.status() == BedStatus.OBSTRUCTED) {
                        sendObstructedMessage(player);
                    }
                    if (currentPoint.isStrawBed() && live.destination() != null) {
                        session.reservedStrawBed = plugin.getStrawBeds().reserveRespawn(player, currentPoint, uuid);
                        if (session.reservedStrawBed == null) {
                            return null;
                        }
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

            if (!bedData.isStrawBed() && bedData.usesCooldown() && !plugin.hasSkipCooldownPermission(player)) {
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
        if (!player.isConnected()) {
            return;
        }
        BedMenuSession session = ACTIVE_SESSIONS.get(player.getUniqueId());
        if (TeleportUtils.isInFlight(player)) {
            if (session != null && session.player == player && session.getMode() == SessionMode.RESPAWN
                    && session.respawnPhase != RespawnPhase.TELEPORTING && session.respawnPhase != RespawnPhase.RECOVERY) {
                session.cancelAllTasks();
                closeSessionView(session);
                enterTeleportRecovery(session);
            }
            sendRespawnTeleportPending(player);
            return;
        }
        String encoded = readPendingSpawn(player);
        PendingSpawn pending = PendingSpawn.decode(encoded);
        if (session != null && session.player == player && session.respawnPhase == RespawnPhase.TELEPORTING) {
            return;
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

        teleportForRespawn(player, encoded, ignored -> destination, arrived -> {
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
        if (session == null || session.player != player || session.getMode() != SessionMode.RESPAWN) {
            return;
        }
        if (session.skyLocation == null) {
            cancelSession(player.getUniqueId());
        } else {
            session.cancelAllTasks();
            closeSessionView(session);
            enterTeleportRecovery(session);
        }
    }

    private static void sendRespawnTeleportFailure(Player player) {
        player.sendMessage(ChatColor.RED + plugin.message("respawn-teleport-failed",
                "Could not reach your default spawn. Use /beds or rejoin to try again."));
    }

    private static void sendRespawnTeleportPending(Player player) {
        player.sendMessage(ChatColor.YELLOW + plugin.message("respawn-teleport-pending",
                "A teleport is still pending. Use /beds after it finishes, or rejoin to recover your spawn."));
    }

    private static void teleportForRespawn(Player player, String pendingDestination, Function<BedMenuSession, Location> destination,
            Consumer<Boolean> onCompletion) {
        if (!player.isConnected()) {
            return;
        }
        UUID playerId = player.getUniqueId();
        BedMenuSession session = ACTIVE_SESSIONS.get(playerId);
        if (session == null || session.player != player || session.getMode() != SessionMode.RESPAWN) {
            cancelSession(playerId);
            session = new BedMenuSession(player, SessionMode.RESPAWN, null);
            ACTIVE_SESSIONS.put(playerId, session);
        }
        startRespawnTeleport(session, pendingDestination, destination, onCompletion);
    }

    private static void startRespawnTeleport(BedMenuSession session, String pendingDestination, Function<BedMenuSession, Location> destination,
            Consumer<Boolean> onCompletion) {
        if (session.respawnPhase == RespawnPhase.TELEPORTING) {
            return;
        }
        Player player = session.player;
        session.respawnPhase = RespawnPhase.TELEPORTING;
        session.cancelAllTasks();
        session.scheduleTransition(0L, () -> {
            closeSessionView(session);
            if (!session.isCurrent() || !player.isConnected()) {
                return;
            }
            if (!Objects.equals(pendingDestination, readPendingSpawn(player))) {
                enterTeleportRecovery(session);
                return;
            }
            if (!teleport(player, () -> destination.apply(session),
                    outcome -> session.runGuarded(() ->
                            finishRespawnTeleport(session, pendingDestination, outcome, onCompletion)))) {
                enterTeleportRecovery(session);
                sendRespawnTeleportPending(player);
            }
        });
    }

    private static void finishRespawnTeleport(BedMenuSession session, String pendingDestination, Outcome outcome,
            Consumer<Boolean> onCompletion) {
        if (!session.isCurrent()) {
            session.releaseStrawBedUse();
            return;
        }
        Player player = session.player;
        if (!Objects.equals(pendingDestination, readPendingSpawn(player))) {
            if (outcome != Outcome.NO_RESPONSE) {
                session.releaseStrawBedUse();
            }
            enterTeleportRecovery(session);
            return;
        }
        if (outcome == Outcome.NO_RESPONSE) {
            enterTeleportRecovery(session);
            sendRespawnTeleportPending(player);
            return;
        }
        boolean arrived = outcome == Outcome.ARRIVED;
        if (arrived) {
            Reservation use = session.reservedStrawBed;
            session.reservedStrawBed = null;
            try {
                player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                cancelSession(player.getUniqueId());
                if (use != null) {
                    plugin.getStrawBeds().completeRespawn(use);
                }
            } finally {
                if (use != null) {
                    use.release();
                }
            }
        } else {
            session.releaseStrawBedUse();
            enterTeleportRecovery(session);
        }
        onCompletion.accept(arrived);
    }

    private static void enterTeleportRecovery(BedMenuSession session) {
        session.respawnPhase = RespawnPhase.RECOVERY;
        releaseRespawnProtectionIfSafe(session);
    }

    private static void releaseRespawnProtectionIfSafe(BedMenuSession session) {
        if (session.skyLocation == null || !stillAtSkyLocation(session.player.getLocation(), session.skyLocation)) {
            session.skyLocation = null;
            session.protectedWorld = null;
            undoPropPlayer(session.player);
        }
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
            point = readSelectedPoint(owner, bedUuid, false);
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
            BedStatus status = sourceStatus(inspectLoadedRespawnPoint(point, invite.bedUuid()).presence());
            if (!status.isPointVerified()) {
                receiver.sendMessage(ChatColor.RED + status.pointUnavailableMessage(plugin));
                return false;
            }
            change = store.acceptShareInvite(invite, receiver.getUniqueId(), ownerName,
                    getRegistrationLimit(receiver, point.getRespawnPointType()));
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

    private static BedMenuEntry getInviteBedEntry(ShareInvite invite) {
        try {
            BedData point = plugin.getPlayerBedStore().readOwnedPoint(invite.senderId(), invite.bedUuid());
            if (point == null) {
                return null;
            }
            var inspection = inspectLoadedRespawnPoint(point, invite.bedUuid());
            var data = inspection.blockData();
            return BedMenuEntry.create(plugin, invite.bedUuid(), point, 1, sourceStatus(inspection.presence()),
                    0L, data, BedMenuEntry.observeStrawUses(plugin, invite.bedUuid(), point,
                            data == null ? null : data.getMaterial()));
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
        return getMenuPage(player, requestedPage, false);
    }

    private static MenuPage getMenuPage(Player player, int requestedPage, boolean deferWear) {
        List<Map.Entry<String, BedData>> points = getMenuPoints(player);
        int totalPages = Math.max(1, Math.ceilDiv(points.size(), PAGE_SIZE));
        int page = Math.clamp(requestedPage, 0, totalPages - 1);
        int start = page * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, points.size());
        List<BedMenuEntry> entries = new ArrayList<>();
        for (int index = start; index < end; index++) {
            var entry = points.get(index);
            entries.add(createMenuEntry(player, entry.getKey(), entry.getValue(), index + 1, deferWear));
        }
        return new MenuPage(page, totalPages, entries);
    }

    private static BedMenuEntry getMenuEntry(Player player, String uuid) {
        List<Map.Entry<String, BedData>> points = getMenuPoints(player);
        for (int index = 0; index < points.size(); index++) {
            var entry = points.get(index);
            if (entry.getKey().equalsIgnoreCase(uuid)) {
                return createMenuEntry(player, entry.getKey(), entry.getValue(), index + 1, true);
            }
        }
        return null;
    }

    private static BedMenuEntry createMenuEntry(Player player, String uuid, BedData bedData, int index, boolean deferWear) {
        LivePoint live = resolvePoint(player, uuid, bedData, deferWear);
        return BedMenuEntry.create(plugin, uuid, bedData, index, live.status(), remainingCooldownSeconds(bedData),
                live.blockData(), live.strawUses());
    }

    private static void observeManagedWear(Player player, List<BedMenuEntry> entries, boolean recheck) {
        entries.replaceAll(entry -> observeManagedWear(player, entry, recheck));
    }

    private static BedMenuEntry observeManagedWear(Player player, BedMenuEntry entry, boolean recheck) {
        if (!entry.bedData().isStrawBed()) {
            return entry;
        }
        if (recheck) {
            // Another row may have held this render open while the mat changed.
            LivePoint live = resolvePoint(player, entry.uuid(), entry.bedData());
            return entry.withObservation(live.status(), remainingCooldownSeconds(entry.bedData()),
                    live.blockData(), live.strawUses());
        }
        if (entry.liveMaterial() == null) {
            return entry;
        }
        var uses = BedMenuEntry.observeStrawUses(plugin, entry.uuid(), entry.bedData(), entry.liveMaterial());
        return entry.withStrawUses(strawStatus(entry.status(), uses), uses);
    }

    private static long remainingCooldownSeconds(BedData bedData) {
        return Math.max(0L, (bedData.getBedCooldown() - System.currentTimeMillis() + 999L) / 1000L);
    }

    private static LivePoint resolvePoint(Player player, String uuid, BedData bedData) {
        return resolvePoint(player, uuid, bedData, false);
    }

    private static LivePoint resolvePoint(Player player, String uuid, BedData bedData, boolean deferWear) {
        var inspection = inspectLoadedRespawnPoint(bedData, uuid);
        if (inspection.presence() == Presence.ABSENT) {
            return new LivePoint(BedStatus.MISSING, null, null);
        }
        BlockData observed = inspection.blockData();
        StrawBedUses uses = !deferWear && observed != null
                ? BedMenuEntry.observeStrawUses(plugin, uuid, bedData, observed.getMaterial()) : null;
        if (isPointDisabled(bedData) && (bedData.isStrawBed() || inspection.presence() == Presence.PRESENT)) {
            return new LivePoint(BedStatus.DISABLED, observed, null, uses);
        }
        if (inspection.presence() == Presence.UNVERIFIABLE) {
            return new LivePoint(inspection.chunkUnloaded() ? BedStatus.UNLOADED : BedStatus.UNVERIFIABLE,
                    null, null);
        }
        if (bedData.isStrawBed() && !deferWear && (uses == null || uses.respawn() == 0)) {
            return new LivePoint(strawStatus(BedStatus.AVAILABLE, uses), observed, null, uses);
        }
        if (observed instanceof RespawnAnchor anchor) {
            if (anchor.getCharges() == 0) {
                return new LivePoint(BedStatus.DEPLETED, observed, null);
            }
        } else if (!plugin.hasSkipCooldownPermission(player) && bedData.getBedCooldown() > System.currentTimeMillis()) {
            return new LivePoint(BedStatus.COOLDOWN, observed, null, uses);
        }

        var result = searchLoadedTerrain(bedData.getBedLocation(), bedData.getSpawnLocation());
        if (result.unavailable()) {
            return new LivePoint(BedStatus.UNLOADED, observed, null, uses);
        }
        return new LivePoint(result.location() == null ? BedStatus.OBSTRUCTED : BedStatus.AVAILABLE,
                observed, result.location(), uses);
    }

    private static BedStatus strawStatus(BedStatus current, StrawBedUses uses) {
        if (current == BedStatus.DISABLED) {
            return current;
        }
        if (uses == null) {
            return BedStatus.UNVERIFIABLE;
        }
        return uses.respawn() == 0 ? BedStatus.DEPLETED : current;
    }

    private static void sendObstructedMessage(Player player) {
        player.sendMessage(ChatColor.RED + plugin.message("respawn-menu-bed-obstructed",
                "Your bed is obstructed. Choose a different registered respawn point."));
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
                        + depletedPointMessage(entry.bedData()));
                case DISABLED -> lore.add(ChatColor.RED + disabledPointMessage(entry.bedData()));
                case UNLOADED -> {
                    if (entry.liveMaterial() == null) {
                        lore.add(unloadedPointLore());
                    }
                    lore.add(ChatColor.YELLOW + plugin.message("respawn-menu-click-respawn",
                            "Left-click to respawn here."));
                }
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
                    lore.add(ChatColor.RED + depletedPointMessage(entry.bedData()));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
                case DISABLED -> {
                    lore.add(ChatColor.RED + disabledPointMessage(entry.bedData()));
                    lore.add(ChatColor.YELLOW + plugin.message("manage-menu-click-manage", "Click to manage this bed."));
                }
                case MISSING, UNLOADED, UNVERIFIABLE -> {
                    lore.add(entry.status() == BedStatus.UNLOADED
                            ? unloadedPointLore()
                            : ChatColor.RED + entry.status().pointUnavailableMessage(plugin));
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

    private static String depletedPointMessage(BedData point) {
        return point.isStrawBed()
                ? plugin.message("straw-bed-respawn-exhausted", "This Straw Bed has no respawn uses left.")
                : plugin.message("respawn-anchor-depleted", "This respawn anchor has no charges.");
    }

    private static String unloadedPointLore() {
        return ChatColor.GRAY
                + plugin.message("respawn-menu-point-retry", "Area unloaded. Select to retry the check.");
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
                        || entry.status() == BedStatus.UNLOADED || entry.status() == BedStatus.UNVERIFIABLE));
    }

    private static void scheduleRespawnTimeout(Player player, BedMenuSession session) {
        long seconds = plugin.getConfig().getLong("respawn-menu-timeout-seconds");
        long ticks = seconds <= 0L ? 1L : Math.min(seconds, (Long.MAX_VALUE / 20L) - 1L) * 20L;
        session.timeoutTask = Bukkit.getScheduler().runTaskLater(plugin, () -> session.runGuarded(() -> {
            if (session.isCurrent() && session.respawnPhase == RespawnPhase.CHOOSING) {
                if (!player.isOnline()) {
                    cancelSession(player.getUniqueId());
                } else if (!tryRespawnAtPrimaryBed(player)) {
                    sendPlayerToDefaultRespawn(player, true);
                }
            }
        }), ticks);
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

        boolean manage = session.getMode() == SessionMode.MANAGE;
        MenuPage page = getMenuPage(player, holder.getPage(), manage);
        if (!hasMenuChoices(session, page)) {
            handleEmptyMenu(player, session.getMode());
            return;
        }

        if (page.index() != holder.getPage()) {
            showListMenu(player, session, page, false);
            return;
        }

        if (manage) {
            observeManagedWear(player, page.entries(), false);
        }
        renderListMenu(holder.getInventory(), page, session, session.renderedRows);
        if (!hasDynamicEntries(page.entries())) {
            session.cancelRefreshTask();
        }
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
        try {
            session.releaseStrawBedUse();
            session.cancelAllTasks();
            closeSessionView(session);
        } finally {
            if (session.getMode() == SessionMode.RESPAWN && protection(session.player) == null) {
                undoPropPlayer(session.player);
            }
        }
    }

    private static void closeSessionView(BedMenuSession session) {
        RespawnMenuHolder holder = session.view;
        session.view = null;
        plugin.getBedrockMenus().close(session.player.getUniqueId(), holder);
        if (isOpenInventory(session.player, holder)) {
            session.player.closeInventory();
        }
    }

    public static void shutdown() {
        releasePointChunkHolds();
        List<BedMenuSession> sessions = List.copyOf(ACTIVE_SESSIONS.values());
        ACTIVE_SESSIONS.clear();
        for (BedMenuSession session : sessions) {
            Player player = session.player;
            try {
                disposeSession(session);
                if (session.skyLocation != null && player.isConnected() && !player.isDead()
                        && !TeleportUtils.isInFlight(player)
                        && stillAtSkyLocation(player.getLocation(), session.skyLocation)) {
                    // The scheduler cannot finish an asynchronous recovery during disable.
                    String encoded = readPendingSpawn(player);
                    PendingSpawn pending = PendingSpawn.decode(encoded);
                    Location destination = pending == null ? null : pending.resolve();
                    if (destination != null && player.teleport(destination)
                            && Objects.equals(encoded, readPendingSpawn(player))) {
                        player.getPersistentDataContainer().remove(PluginKeys.spawnLoc());
                    }
                }
            } catch (RuntimeException exception) {
                plugin.getLogger().log(Level.WARNING, "Could not finish respawn cleanup for " + player.getName(), exception);
            }
        }
        TeleportUtils.shutdown();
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

    private record ListRowDisplay(Material material, int amount, String name, List<String> lore, String uuid,
                                  BedStatus status) {
    }

    private record RenderedListRow(BedMenuEntry entry, ListRowDisplay display, ItemStack item) {
    }

    private record LivePoint(BedStatus status, BlockData blockData, Location destination, StrawBedUses strawUses) {
        private LivePoint(BedStatus status, BlockData blockData, Location destination) {
            this(status, blockData, destination, null);
        }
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
        private boolean awaitingEndReturn;
        private World protectedWorld;

        private boolean offerSelection;
        private long openDelayTicks;
        private PendingSpawn defaultSpawn;
        private Location requestedSkyLocation;
        private Location skyLocation;
        private RespawnMenuHolder view;
        private long selection;
        private long displayRequest;
        private BukkitTask transitionTask;
        private BukkitTask timeoutTask;
        private BukkitTask refreshTask;
        private RenderedListRow[] renderedRows;
        private CompletableFuture<Void> pointChunks;
        private Reservation reservedStrawBed;
        private int listPage = 0;

        private BedMenuSession(Player player, SessionMode mode, Location deathLocation) {
            this.player = player;
            this.mode = mode;
            this.deathLocation = deathLocation;
        }

        private void releaseStrawBedUse() {
            if (reservedStrawBed != null) {
                reservedStrawBed.release();
                reservedStrawBed = null;
            }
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
            return player == viewer && player.isConnected() && isCurrent() && view == holder
                    && (mode == SessionMode.MANAGE || respawnPhase == RespawnPhase.CHOOSING);
        }

        private void runGuarded(Runnable action) {
            try {
                action.run();
            } catch (RuntimeException failure) {
                if (mode == SessionMode.RESPAWN && isCurrent()) {
                    cancelSession(player.getUniqueId());
                }
                throw failure;
            }
        }

        private void scheduleTransition(long delayTicks, Runnable action) {
            if (!isCurrent()) {
                return;
            }
            cancelTransition();
            transitionTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
                transitionTask = null;
                if (isCurrent()) {
                    if (player.isConnected()) {
                        runGuarded(action);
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
            renderedRows = null;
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
