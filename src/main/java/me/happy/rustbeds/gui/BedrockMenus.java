package me.happy.rustbeds.gui;

import me.happy.rustbeds.RustBeds;
import me.happy.rustbeds.gui.BedrockFormTransport.Button;
import me.happy.rustbeds.utils.PluginKeys;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class BedrockMenus {
    // The resource pack recognizes this formatting sequence on read-only rows.
    private static final String DETAILS_ROW_MARKER = "§r§0§r§0§r§0§r";

    private final Forms forms;

    public BedrockMenus(RustBeds plugin) {
        this.forms = new Forms(plugin);
    }

    public boolean isBedrockPlayer(Player player) {
        return forms.findClient(player).client() != null;
    }

    public Delivery open(Player player, Inventory inventory, String title, int informationSlot, Object menu,
            IntFunction<BedMenuEntry> pointAtSlot, BooleanSupplier canRespond, IntConsumer onSelect, Runnable onClose,
            boolean details, Consumer<Boolean> openPointView) {
        return forms.open(player, inventory, title, informationSlot, menu, pointAtSlot, canRespond, onSelect, onClose,
                details, openPointView);
    }

    public Delivery rename(Player player, String title, String label, String currentName, Object prompt,
            Consumer<String> onSubmit, Runnable onClose) {
        return forms.rename(player, title, label, currentName, prompt, onSubmit, onClose);
    }

    public void close(UUID playerId, Object menu) {
        forms.close(playerId, menu);
    }

    public boolean forget(UUID playerId) {
        return forms.forget(playerId);
    }

    public boolean isCurrentResponse(Player player, Object menu) {
        return forms.responses.get(player.getUniqueId()) == menu;
    }

    public BooleanSupplier captureView(Player player) {
        UUID playerId = player.getUniqueId();
        var form = forms.openForms.get(playerId);
        var response = forms.responses.get(playerId);
        return () -> forms.openForms.get(playerId) == form && forms.responses.get(playerId) == response;
    }

    public void discardResponse(UUID playerId) {
        forms.responses.remove(playerId);
    }

    public enum Delivery {
        UNSUPPORTED, SENT, FAILED
    }

    private static String pointTexture(BedMenuEntry point) {
        if (point == null || point.liveMaterial() == null) {
            return null;
        }
        return point.liveMaterial() == Material.RESPAWN_ANCHOR
                ? "textures/blocks/respawn_anchor_side" + Math.clamp(point.currentCharges(), 0, 4)
                : bedTexture(point.liveMaterial());
    }

    private static String bedTexture(Material material) {
        if (material == Material.STRAW_BED) {
            return "textures/items/wheat";
        }
        if (material == Material.LIGHT_GRAY_BED) {
            return "textures/items/bed_silver";
        }
        String name = material.name();
        if (!name.endsWith("_BED") || name.startsWith("LEGACY_")) {
            return null;
        }
        return "textures/items/bed_" + name.substring(0, name.length() - "_BED".length()).toLowerCase(Locale.ROOT);
    }

    private static final class Forms {
        private static final LegacyComponentSerializer LEGACY_TEXT = LegacyComponentSerializer.legacySection();

        private final RustBeds plugin;
        private final Map<UUID, OpenForm> openForms = new HashMap<>();
        private final Map<UUID, Object> responses = new HashMap<>();
        private final Set<String> failedProviders = new HashSet<>();

        private Forms(RustBeds plugin) {
            this.plugin = plugin;
        }

        private BedrockFormTransport.Lookup findClient(Player player) {
            return BedrockFormTransport.find(player.getUniqueId(), this::logFormFailure);
        }

        private Delivery open(Player player, Inventory inventory, String title, int informationSlot, Object menu,
                IntFunction<BedMenuEntry> pointAtSlot, BooleanSupplier canRespond, IntConsumer onSelect, Runnable onClose,
                boolean details, Consumer<Boolean> openPointView) {
            var lookup = findClient(player);
            BedrockFormTransport client = lookup.client();
            if (client == null) {
                closePrevious(player.getUniqueId());
                return lookup.unavailableDelivery();
            }

            List<Button> buttons = new ArrayList<>();
            List<String> information = new ArrayList<>();
            List<PointDetails> pointDetails = new ArrayList<>();
            String detailsTitle = plugin.message("beds-point-details", "Respawn point details");
            boolean respawnList = inventory.getHolder() instanceof RespawnMenuHolder holder
                    && holder.getViewType() == RespawnMenuHolder.ViewType.RESPAWN_LIST;
            String manageHint = ChatColor.stripColor(plugin.message("manage-menu-click-manage", "Click to manage this bed."));
            String respawnHint = ChatColor.stripColor(plugin.message("respawn-menu-click-respawn",
                    "Left-click to respawn here."));
            boolean hasSavedPoints = false;
            // The caller built this screen's lore, actions and slot identities from the same entries.
            for (int slot = 0; slot < inventory.getSize(); slot++) {
                ItemStack item = inventory.getItem(slot);
                if (item == null || !item.hasItemMeta()) {
                    continue;
                }

                ItemMeta meta = item.getItemMeta();
                Component displayName = meta.displayName();
                String name = displayName == null ? "" : LEGACY_TEXT.serialize(displayName);
                if (ChatColor.stripColor(name).isBlank()) {
                    continue;
                }

                List<Component> sourceLore = meta.lore();
                List<String> lore = sourceLore == null ? List.of() : sourceLore.stream().map(LEGACY_TEXT::serialize).toList();
                BedMenuEntry point = pointAtSlot.apply(slot);
                String image = pointTexture(point);
                boolean preview = slot == informationSlot && point != null;
                boolean savedPoint = point != null && isSavedPoint(meta);
                if (preview || savedPoint) {
                    if (details) {
                        pointDetails.add(new PointDetails(name, preview ? lore : detailsLore(lore, manageHint, respawnHint),
                                image));
                        continue;
                    }
                    if (point.maxCharges() > 0) {
                        name += "\n" + RespawnPointMenuLore.anchorChargesLine(plugin, point);
                    }
                    if (preview) {
                        buttons.add(Button.choice(name + buttonSubtitle(lore, false), image,
                                () -> openPointView.accept(true)));
                        continue;
                    }
                    hasSavedPoints = true;
                }
                if (details && slot != informationSlot) {
                    continue;
                }
                if (slot == informationSlot || item.getType() == Material.GRAY_DYE) {
                    information.add(lore.isEmpty() ? name : name + "\n" + String.join("\n", lore));
                    continue;
                }

                int selectedSlot = slot;
                buttons.add(Button.choice(name + buttonSubtitle(lore, respawnList && savedPoint), image,
                        () -> onSelect.accept(selectedSlot)));
            }

            if (details) {
                return showDetails(player, client, menu, detailsTitle, pointDetails, String.join("\n\n", information),
                        canRespond, () -> openPointView.accept(false));
            }
            if (hasSavedPoints) {
                buttons.add(Button.choice(detailsTitle, null, () -> openPointView.accept(true)));
            }
            return showChoices(player, client, menu, title, String.join("\n\n", information), buttons, canRespond, onClose);
        }

        private Delivery showDetails(Player player, BedrockFormTransport client, Object menu, String title,
                List<PointDetails> details, String information, BooleanSupplier canRespond, Runnable onBack) {
            boolean useLayoutPack = plugin.getConfig().getBoolean("bedrock-details-layout-pack");
            List<Button> rows = new ArrayList<>();
            List<String> text = new ArrayList<>();
            for (PointDetails point : details) {
                List<String> lore = point.lore().stream().filter(line -> !line.isEmpty()).toList();
                String description = lore.isEmpty() ? point.name() : point.name() + "\n" + String.join("\n", lore);
                if (useLayoutPack && point.image() != null) {
                    rows.add(new Button(DETAILS_ROW_MARKER + description, point.image(), onBack));
                } else {
                    text.add(description);
                }
            }
            String content = details.isEmpty() ? information : String.join("\n\n", text);
            return showChoices(player, client, menu, title, content, rows, canRespond, onBack);
        }

        private Delivery showChoices(Player player, BedrockFormTransport client, Object menu,
                String title, String content, List<Button> buttons, BooleanSupplier canRespond, Runnable onClose) {
            OpenForm pending = new OpenForm(menu, client, canRespond);
            return show(player.getUniqueId(), pending, () -> client.sendChoices(title, content, buttons, button -> {
                boolean selected = button >= 0 && button < buttons.size();
                complete(player, pending, selected, selected ? buttons.get(button).action() : onClose);
            }, () -> complete(player, pending, false, onClose)));
        }

        private Delivery rename(Player player, String title, String label, String currentName, Object prompt,
                Consumer<String> onSubmit, Runnable onClose) {
            var lookup = findClient(player);
            BedrockFormTransport client = lookup.client();
            if (client == null) {
                closePrevious(player.getUniqueId());
                return lookup.unavailableDelivery();
            }

            OpenForm pending = new OpenForm(prompt, client, () -> true);
            return show(player.getUniqueId(), pending, () -> client.sendRename(title, label, currentName,
                    name -> complete(player, pending, false, () -> onSubmit.accept(name)),
                    () -> complete(player, pending, false, onClose)));
        }

        private void close(UUID playerId, Object menu) {
            if (responses.get(playerId) == menu) {
                responses.remove(playerId);
            }
            OpenForm pending = openForms.get(playerId);
            if (pending != null && pending.menu() == menu) {
                closePrevious(playerId);
            }
        }

        private boolean forget(UUID playerId) {
            responses.remove(playerId);
            return openForms.remove(playerId) != null;
        }

        private void closePrevious(UUID playerId) {
            responses.remove(playerId);
            OpenForm previous = openForms.remove(playerId);
            if (previous != null) {
                previous.client().closeForm();
            }
        }

        private Delivery show(UUID playerId, OpenForm pending, Supplier<Delivery> send) {
            closePrevious(playerId);
            openForms.put(playerId, pending);
            Delivery delivery = send.get();
            // Provider callbacks run on the server thread later, even if the provider called them during send.
            if (delivery == Delivery.FAILED && openForms.get(playerId) == pending) {
                closePrevious(playerId);
            }
            return delivery;
        }

        private void logFormFailure(String provider, Throwable failure) {
            if (failedProviders.add(provider)) {
                plugin.getLogger().log(Level.WARNING, "Could not use Bedrock forms through " + provider, failure);
            }
        }

        private void complete(Player player, OpenForm pending, boolean selected, Runnable action) {
            if (!plugin.isEnabled()) {
                return;
            }

            Bukkit.getScheduler().runTask(plugin, () -> {
                UUID playerId = player.getUniqueId();
                if (openForms.get(playerId) == pending && player.isConnected()) {
                    openForms.remove(playerId);
                    if (pending.canRespond().getAsBoolean()) {
                        if (selected && (pending.menu() instanceof AdminBedsMenuHolder
                                || pending.menu() instanceof RespawnMenuHolder)) {
                            responses.put(playerId, pending.menu());
                        }
                        action.run();
                    }
                }
            });
        }

        private static String buttonSubtitle(List<String> lore, boolean showAllStatusLines) {
            // Status lines follow a blank separator after the saved point's metadata.
            int separator = lore.indexOf("");
            int line = separator + 1;
            if (line >= lore.size()) {
                return "";
            }
            return "\n" + (showAllStatusLines ? String.join("\n", lore.subList(line, lore.size())) : lore.get(line));
        }

        private static List<String> detailsLore(List<String> lore, String manageHint, String respawnHint) {
            if (lore.isEmpty()) {
                return lore;
            }
            String last = ChatColor.stripColor(lore.getLast());
            if (!last.equals(manageHint) && !last.equals(respawnHint)) {
                return lore;
            }
            return lore.subList(0, lore.size() - 1);
        }

        private static boolean isSavedPoint(ItemMeta meta) {
            var data = meta.getPersistentDataContainer();
            return data.has(PluginKeys.menuStatus(), PersistentDataType.STRING)
                    || data.has(PluginKeys.adminBed(), PersistentDataType.STRING);
        }

        private record OpenForm(Object menu, BedrockFormTransport client, BooleanSupplier canRespond) {
        }

        private record PointDetails(String name, List<String> lore, String image) {
        }
    }
}
