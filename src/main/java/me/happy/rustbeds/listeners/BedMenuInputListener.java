package me.happy.rustbeds.listeners;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.gui.AdminBedsMenuHolder;
import me.happy.rustbeds.gui.BedrockMenus.Delivery;
import me.happy.rustbeds.gui.MenuItems;
import me.happy.rustbeds.gui.RespawnMenuHolder;
import me.happy.rustbeds.models.BedData;
import me.happy.rustbeds.models.PlayerBedsData;
import me.happy.rustbeds.utils.AuditLog;
import me.happy.rustbeds.utils.PluginKeys;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.MenuType;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.persistence.PersistentDataType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static me.happy.rustbeds.utils.PlayerUtils.loadPlayerBedsData;
import static me.happy.rustbeds.utils.PlayerUtils.savePlayerBedsData;
import static me.happy.rustbeds.utils.PlayerUtils.sendStorageFailure;

public class BedMenuInputListener implements Listener {
    private static final Map<UUID, RenamePrompt> RENAME_PROMPTS = new HashMap<>();
    private static final Map<UUID, RenamePrompt> CLOSED_ANVILS = new HashMap<>();
    private static final int ANVIL_RESULT_SLOT = 2;
    private static final int MAX_NAME_LENGTH = 50;

    private static RustBeds plugin;
    private final JavaMenuClicks javaClicks = new JavaMenuClicks();

    public BedMenuInputListener(RustBeds plugin) {
        BedMenuInputListener.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        InventoryView view = event.getView();
        Inventory top = view.getTopInventory();
        int topSize = top.getSize();
        if (event.getRawSlots().stream().noneMatch(slot -> slot >= 0 && slot < topSize)) {
            return;
        }

        InventoryHolder holder = top.getHolder(false);
        if (holder instanceof RespawnMenuHolder || holder instanceof AdminBedsMenuHolder
                || (event.getWhoClicked() instanceof Player player && getAnvilPrompt(player, view) != null)) {
            event.setCancelled(true);
        }
    }

    public static void beginRenamePrompt(Player player, String bedUuid, int returnPage, String currentName) {
        beginRenamePrompt(player, RenamePrompt.player(bedUuid, returnPage, currentName));
    }

    public static void beginRenamePrompt(Player admin, UUID ownerId, String bedUuid, int returnPage,
            String currentName) {
        beginRenamePrompt(admin, RenamePrompt.admin(ownerId, bedUuid, returnPage, currentName));
    }

    private static void beginRenamePrompt(Player player, RenamePrompt prompt) {
        if (!canRename(player, prompt)) {
            return;
        }
        CLOSED_ANVILS.remove(player.getUniqueId());
        RENAME_PROMPTS.put(player.getUniqueId(), prompt);
        Delivery delivery = plugin.getBedrockMenus().rename(player,
                plugin.message("rename-anvil-title", "Rename respawn point"),
                plugin.message("rename-anvil-input-lore", "Enter a new respawn point name."),
                prompt.currentName(), prompt, input -> handleBedrockRename(player, prompt, input), () -> {
                    if (!isCurrentPrompt(player, prompt) || !canRename(player, prompt)) {
                        return;
                    }
                    RENAME_PROMPTS.remove(player.getUniqueId());
                    player.sendMessage(ChatColor.YELLOW + plugin.message("rename-prompt-cancelled", "Renaming cancelled."));
                    reopenPromptMenu(player, prompt);
                });
        switch (delivery) {
            case SENT -> { }
            case UNSUPPORTED -> openRenameAnvil(player, prompt);
            case FAILED -> {
                if (isCurrentPrompt(player, prompt)) {
                    RENAME_PROMPTS.remove(player.getUniqueId());
                    player.sendMessage(ChatColor.RED + plugin.message("bedrock-rename-form-failed",
                            "Could not open the Bedrock rename form. Choose Rename to try again."));
                    reopenPromptMenu(player, prompt);
                }
            }
        }
    }

    private static void handleBedrockRename(Player player, RenamePrompt prompt, String input) {
        if (!isCurrentPrompt(player, prompt) || !canRename(player, prompt)) {
            return;
        }

        RENAME_PROMPTS.remove(player.getUniqueId());
        String name = input == null ? "" : input.replaceAll("[\\x00-\\x1F\\x7F\u00A7]", "").trim();
        if (name.isBlank()) {
            player.sendMessage(ChatColor.RED + plugin.message("rename-prompt-empty",
                    "Respawn point name cannot be empty."));
        } else if (name.length() > MAX_NAME_LENGTH) {
            player.sendMessage(ChatColor.RED + plugin.message("rename-prompt-too-long",
                    "Respawn point names can be at most {1} characters.")
                    .replace("{1}", Integer.toString(MAX_NAME_LENGTH)));
        } else {
            handleRenameInput(player, prompt, name);
            return;
        }
        beginRenamePrompt(player, new RenamePrompt(prompt.ownerId(), prompt.bedUuid(), prompt.returnPage(),
                prompt.currentName(), null));
    }

    private static boolean isCurrentPrompt(Player player, RenamePrompt prompt) {
        return RENAME_PROMPTS.get(player.getUniqueId()) == prompt;
    }

    private static boolean canRename(Player player, RenamePrompt prompt) {
        if (!RespawnMenuHandler.canOpenManagement(player)) {
            return false;
        }
        if (!prompt.isAdminPrompt() || plugin.hasAdminPermission(player)) {
            return true;
        }
        if (isCurrentPrompt(player, prompt)) {
            RENAME_PROMPTS.remove(player.getUniqueId());
        }
        plugin.getBedrockMenus().close(player.getUniqueId(), prompt);
        AnvilView view = prompt.anvilView();
        if (view != null && player.getOpenInventory() == view) {
            clearRenameAnvilItems(view);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (player.isOnline() && player.isConnected() && player.getOpenInventory() == view) {
                    player.closeInventory();
                    cleanPlayerRenameItems(player);
                }
            });
        }
        AdminBedsMenuHandler.sendPermissionDenied(player);
        return false;
    }

    @EventHandler
    public void onPrepareAnvil(PrepareAnvilEvent event) {
        Player player = getPromptPlayer(event.getView());
        if (player == null) {
            return;
        }

        RenamePrompt prompt = getAnvilPrompt(player, event.getView());
        if (prompt == null) {
            return;
        }

        AnvilView view = event.getView();
        view.setRepairCost(0);
        view.setRepairItemCountCost(0);
        view.setMaximumRepairCost(0);
        event.setResult(createRenameResultItem(getAnvilRenameText(view, prompt)));
    }

    @EventHandler
    public void onAnvilClick(InventoryClickEvent event) {
        Player player = getPromptPlayer(event.getView());
        if (player == null) {
            return;
        }

        InventoryView view = event.getView();
        RenamePrompt prompt = getAnvilPrompt(player, view);
        if (prompt == null) {
            return;
        }

        event.setCancelled(true);
        if (prompt.isAdminPrompt() && !plugin.hasAdminPermission(player)) {
            javaClicks.queue(plugin, player, view, () -> {
                if (isCurrentPrompt(player, prompt)) {
                    canRename(player, prompt);
                }
            });
            return;
        }
        if (event.getRawSlot() != ANVIL_RESULT_SLOT) {
            return;
        }

        RenameSelection selection = new RenameSelection(prompt, getAnvilRenameText(view, prompt).trim());
        javaClicks.queue(plugin, player, view, () -> submitRename(player, selection));
    }

    private static void submitRename(Player player, RenameSelection selection) {
        RenamePrompt prompt = selection.prompt();
        if (getAnvilPrompt(player, player.getOpenInventory()) != prompt || !canRename(player, prompt)) {
            return;
        }
        if (selection.input().isBlank()) {
            player.sendMessage(ChatColor.RED + plugin.message("rename-prompt-empty",
                    "Respawn point name cannot be empty."));
            return;
        }

        RENAME_PROMPTS.remove(player.getUniqueId());
        clearRenameAnvilItems(prompt.anvilView());
        player.closeInventory();
        cleanPlayerRenameItems(player);
        handleRenameInput(player, prompt, selection.input());
    }

    @EventHandler
    public void onAnvilClose(InventoryCloseEvent event) {
        javaClicks.discard(event.getView());
        if (!(event.getInventory() instanceof AnvilInventory)) {
            return;
        }

        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }

        RenamePrompt prompt = getAnvilPrompt(player, event.getView());
        if (prompt == null) {
            return;
        }
        UUID playerId = player.getUniqueId();
        RENAME_PROMPTS.remove(playerId);
        CLOSED_ANVILS.put(playerId, prompt);
        clearRenameAnvilItems(event.getInventory());
        boolean openingAnotherView = event.getReason() == InventoryCloseEvent.Reason.OPEN_NEW;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (CLOSED_ANVILS.get(playerId) != prompt) {
                return;
            }
            CLOSED_ANVILS.remove(playerId);
            if (!player.isOnline() || !player.isConnected() || RENAME_PROMPTS.containsKey(playerId)) {
                return;
            }
            cleanPlayerRenameItems(player);
            if (openingAnotherView || player.getOpenInventory().getTopInventory().getType() != InventoryType.CRAFTING
                    || !canRename(player, prompt)) {
                return;
            }
            player.sendMessage(ChatColor.YELLOW + plugin.message("rename-prompt-cancelled", "Renaming cancelled."));
            reopenPromptMenu(player, prompt);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        CLOSED_ANVILS.remove(playerId);
        RenamePrompt prompt = RENAME_PROMPTS.remove(playerId);
        if (prompt != null) {
            plugin.getBedrockMenus().close(playerId, prompt);
        }
        cleanPlayerRenameItems(event.getPlayer());
    }

    private static void handleRenameInput(Player player, RenamePrompt prompt, String input) {
        if (input.isBlank()) {
            player.sendMessage(ChatColor.RED + plugin.message("rename-prompt-empty", "Bed name cannot be empty."));
            reopenPromptMenu(player, prompt);
            return;
        }

        if (prompt.isAdminPrompt()) {
            handleAdminRenameInput(player, prompt, input);
            return;
        }

        handlePlayerRenameInput(player, prompt, input);
    }

    private static void handlePlayerRenameInput(Player player, RenamePrompt prompt, String input) {
        PlayerBedsData playerBedsData = loadPlayerBedsData(player);
        if (playerBedsData == null || playerBedsData.getPlayerBedData() == null) {
            player.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "You have not registered this bed!"));
            RespawnMenuHandler.openManageMenu(player, prompt.returnPage());
            return;
        }

        BedData bedData = playerBedsData.getPlayerBedData().get(prompt.bedUuid());
        if (bedData == null) {
            player.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "You have not registered this bed!"));
            RespawnMenuHandler.openManageMenu(player, prompt.returnPage());
            return;
        }

        String oldName = bedData.getBedName();
        bedData.setBedName(input);
        if (savePlayerBedsData(player, playerBedsData)) {
            AuditLog.logPlayerRename(player, prompt.bedUuid(), bedData, oldName, input);
            player.sendMessage(plugin.renameSuccessMessage(bedData.getRespawnPointType()));
        } else {
            sendStorageFailure(player);
        }
        RespawnMenuHandler.openManageMenu(player, prompt.returnPage());
    }

    private static void handleAdminRenameInput(Player admin, RenamePrompt prompt, String input) {
        if (!canRename(admin, prompt)) {
            return;
        }
        OfflinePlayer owner = Bukkit.getOfflinePlayer(prompt.ownerId());
        PlayerBedsData playerBedsData = loadPlayerBedsData(owner);
        if (playerBedsData == null || playerBedsData.getPlayerBedData() == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player has no registered beds."));
            AdminBedsMenuHandler.openOwnerMenu(admin, 0);
            return;
        }

        BedData bedData = playerBedsData.getPlayerBedData().get(prompt.bedUuid());
        if (bedData == null) {
            admin.sendMessage(ChatColor.RED + plugin.message("bed-not-registered-message",
                    "That player no longer has that bed saved."));
            AdminBedsMenuHandler.openOwnerBedsMenu(admin, prompt.ownerId(), prompt.returnPage());
            return;
        }

        if (!canRename(admin, prompt)) {
            return;
        }
        String oldName = bedData.getBedName();
        bedData.setBedName(input);
        if (savePlayerBedsData(owner, playerBedsData)) {
            AuditLog.logAdminRename(admin, owner, prompt.bedUuid(), bedData, oldName, input);
            admin.sendMessage(ChatColor.YELLOW + plugin.renameSuccessMessage(bedData.getRespawnPointType()));
        } else {
            sendStorageFailure(admin);
        }
        AdminBedsMenuHandler.openActionMenu(admin, prompt.ownerId(), prompt.returnPage(), prompt.bedUuid());
    }

    private static void reopenPromptMenu(Player player, RenamePrompt prompt) {
        if (prompt.isAdminPrompt()) {
            AdminBedsMenuHandler.openActionMenu(player, prompt.ownerId(), prompt.returnPage(), prompt.bedUuid());
            return;
        }

        RespawnMenuHandler.openManageMenu(player, prompt.returnPage());
    }

    private static void openRenameAnvil(Player player, RenamePrompt prompt) {
        AnvilView view = MenuType.ANVIL.builder()
                .title(MenuItems.text(plugin.message("rename-anvil-title", "Rename respawn point")))
                .checkReachable(false)
                .build(player);
        RenamePrompt anvilPrompt = new RenamePrompt(prompt.ownerId(), prompt.bedUuid(), prompt.returnPage(),
                prompt.currentName(), view);
        RENAME_PROMPTS.put(player.getUniqueId(), anvilPrompt);
        player.openInventory(view);
        if (player.getOpenInventory() != view) {
            if (isCurrentPrompt(player, anvilPrompt)) {
                RENAME_PROMPTS.remove(player.getUniqueId());
                reopenPromptMenu(player, anvilPrompt);
            }
            return;
        }
        if (!isCurrentPrompt(player, anvilPrompt) || !canRename(player, anvilPrompt)) {
            return;
        }

        AnvilInventory anvilInventory = view.getTopInventory();
        anvilInventory.setFirstItem(createRenameInputItem(prompt.currentName()));
        view.setRepairCost(0);
        view.setMaximumRepairCost(0);
        anvilInventory.setResult(createRenameResultItem(prompt.currentName()));
    }

    private static ItemStack createRenameInputItem(String currentName) {
        ItemStack item = new ItemStack(Material.NAME_TAG, 1);
        ItemMeta meta = item.getItemMeta();
        MenuItems.setName(meta, currentName);
        MenuItems.setLore(meta, List.of(ChatColor.GRAY + plugin.message("rename-anvil-input-lore",
                "Enter a new respawn point name.")));
        meta.getPersistentDataContainer().set(PluginKeys.renameAnvilItem(), PersistentDataType.BOOLEAN, true);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static ItemStack createRenameResultItem(String renameText) {
        ItemStack item = new ItemStack(Material.NAME_TAG, 1);
        ItemMeta meta = item.getItemMeta();
        String displayName = renameText == null || renameText.isBlank()
                ? plugin.message("rename-anvil-empty-name", "New respawn point name")
                : renameText;
        MenuItems.setName(meta, displayName);
        MenuItems.setLore(meta, List.of(ChatColor.GRAY + plugin.message("rename-anvil-save-lore",
                "Click the result to save this name.")));
        meta.getPersistentDataContainer().set(PluginKeys.renameAnvilItem(), PersistentDataType.BOOLEAN, true);
        MenuItems.applyMenuMeta(item, meta);
        return item;
    }

    private static String getAnvilRenameText(InventoryView view, RenamePrompt prompt) {
        if (view instanceof AnvilView anvilView && anvilView.getRenameText() != null) {
            return anvilView.getRenameText();
        }
        return prompt.currentName();
    }

    private static Player getPromptPlayer(InventoryView view) {
        if (!(view.getTopInventory() instanceof AnvilInventory)) {
            return null;
        }
        if (!(view.getPlayer() instanceof Player player)) {
            return null;
        }
        return player;
    }

    private static RenamePrompt getAnvilPrompt(Player player, InventoryView view) {
        RenamePrompt prompt = RENAME_PROMPTS.get(player.getUniqueId());
        return prompt != null && prompt.anvilView() == view ? prompt : null;
    }

    private static String normalizeCurrentName(String currentName) {
        String stripped = ChatColor.stripColor(currentName);
        if (stripped != null && !stripped.isBlank()) {
            return stripped.trim();
        }
        if (currentName != null && !currentName.isBlank()) {
            return currentName.trim();
        }
        return plugin.message("rename-anvil-empty-name", "New respawn point name");
    }

    private static void clearRenameAnvilItems(InventoryView view) {
        clearRenameAnvilItems(view.getTopInventory());
    }

    private static void clearRenameAnvilItems(org.bukkit.inventory.Inventory inventory) {
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isRenameAnvilItem(inventory.getItem(slot))) {
                inventory.setItem(slot, null);
            }
        }
    }

    private static void cleanPlayerRenameItems(Player player) {
        org.bukkit.inventory.Inventory inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            if (isRenameAnvilItem(inventory.getItem(slot))) {
                inventory.setItem(slot, null);
            }
        }
    }

    private static boolean isRenameAnvilItem(ItemStack item) {
        return item != null
                && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer()
                        .has(PluginKeys.renameAnvilItem(), PersistentDataType.BOOLEAN);
    }

    private record RenameSelection(RenamePrompt prompt, String input) {
    }

    private record RenamePrompt(UUID ownerId, String bedUuid, int returnPage, String currentName, AnvilView anvilView) {
        static RenamePrompt player(String bedUuid, int returnPage, String currentName) {
            return new RenamePrompt(null, bedUuid, returnPage, normalizeCurrentName(currentName), null);
        }

        static RenamePrompt admin(UUID ownerId, String bedUuid, int returnPage, String currentName) {
            return new RenamePrompt(ownerId, bedUuid, returnPage, normalizeCurrentName(currentName), null);
        }

        boolean isAdminPrompt() {
            return ownerId != null;
        }
    }
}
