package me.happy.rustbeds;

import com.destroystokyo.paper.event.player.PlayerSetSpawnEvent;
import io.papermc.paper.block.bed.BedEnterAction;
import io.papermc.paper.block.bed.BedEnterProblem;
import io.papermc.paper.block.bed.BedRuleResult;
import me.happy.rustbeds.listeners.BedDestroyedListener;
import me.happy.rustbeds.utils.BedsUtils;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static me.happy.rustbeds.RegistrationQuotaProbe.require;

final class RegistrationInteractionChecks implements Listener {
    private final RustBeds plugin;
    private final World world;
    private final List<String> messages = new ArrayList<>();
    private final Player player;
    private Block deniedBed;
    private Block deniedClick;
    private Block deniedSpawn;
    private Location redirectedSpawn;

    private RegistrationInteractionChecks(RustBeds plugin, World world) {
        this.plugin = plugin;
        this.world = world;
        this.player = actor(UUID.randomUUID());
    }

    static void run(JavaPlugin probe, RustBeds plugin, World world) throws Exception {
        var checks = new RegistrationInteractionChecks(plugin, world);
        Bukkit.getPluginManager().registerEvents(checks, probe);
        int maxBeds = plugin.getConfig().getInt("max-beds");
        try {
            checks.checkBeds();
            checks.checkAnchors();
            checks.checkAtomicRegistration();
            checks.checkReplacementAfterCaptureFailure(false, 372);
            checks.checkReplacementAfterCaptureFailure(true, 376);
        } finally {
            plugin.getConfig().set("max-beds", maxBeds);
            HandlerList.unregisterAll(checks);
        }
    }

    private void checkBeds() throws Exception {
        deniedBed = RegistrationQuotaProbe.placeBed(world, 320);
        var denied = bedEnter(player, deniedBed, BedRuleResult.ALLOWED);
        denied.callEvent();
        require(denied.useBed() == Event.Result.DENY, "late protection denied bed use");
        require(BedsUtils.getRespawnPointUuid(deniedBed) == null, "protected bed acquired no registry ID");

        Block head = RegistrationQuotaProbe.placeBed(world, 324);
        Block foot = head.getRelative(BlockFace.WEST);
        foot.setType(Material.AIR, false);
        bedEnter(player, head, BedRuleResult.ALLOWED).callEvent();
        require(BedsUtils.getRespawnPointUuid(head) == null, "an orphaned head cannot register");
        Bed wrongFoot = (Bed) Bukkit.createBlockData(Material.BLUE_BED);
        wrongFoot.setFacing(BlockFace.EAST);
        wrongFoot.setPart(Bed.Part.FOOT);
        foot.setBlockData(wrongFoot, false);
        bedEnter(player, head, BedRuleResult.ALLOWED).callEvent();
        bedEnter(player, foot, BedRuleResult.ALLOWED).callEvent();
        require(BedsUtils.getRespawnPointUuid(head) == null, "mismatched halves cannot register from either side");

        RegistrationQuotaProbe.placeBed(world, 324);
        plugin.getConfig().set("max-beds", 1);
        var daytime = bedEnter(player, foot, BedRuleResult.TOO_MUCH_LIGHT);
        daytime.callEvent();
        String uuid = BedsUtils.getRespawnPointUuid(head);
        require(daytime.isCancelled() && daytime.useBed() == Event.Result.DEFAULT && uuid != null,
                "daytime sleep refusal still permits spawn registration at the foot");
        var saved = plugin.getPlayerBedStore().readOwnedPoint(player.getUniqueId(), uuid);
        require(saved != null && saved.getBedLocation().getBlock().equals(head)
                        && uuid.equals(BedsUtils.getRespawnPointUuid(foot)),
                "both halves resolve to the same saved head and UUID");
        int before = messages.size();
        bedEnter(player, head, BedRuleResult.ALLOWED).callEvent();
        bedEnter(player, foot, BedRuleResult.ALLOWED).callEvent();
        require(messages.size() == before, "either half of an owned bed is idempotent at the cap");

        foot.setType(Material.AIR, false);
        head.setType(Material.AIR, false);
        var replaced = List.of(foot.getState(), head.getState());
        RegistrationQuotaProbe.placeBed(world, 324);
        new BlockMultiPlaceEvent(replaced, foot.getRelative(BlockFace.DOWN), ItemStack.of(Material.RED_BED),
                player, true, EquipmentSlot.HAND).callEvent();
        require(BedsUtils.getRespawnPointUuid(head) == null, "bed replacement clears the original UUID from the head");
        bedEnter(player, head, BedRuleResult.ALLOWED).callEvent();
        String replacementId = BedsUtils.getRespawnPointUuid(head);
        require(replacementId != null && !uuid.equals(replacementId)
                        && plugin.getPlayerBedStore().readOwnedPoint(player.getUniqueId(), uuid) == null,
                "the replacement bed registers with a fresh UUID at the quota");
    }

    private void checkAnchors() throws Exception {
        plugin.getConfig().set("max-beds", 5);
        Block left = chargedAnchor(336);
        Block right = chargedAnchor(337);
        deniedClick = left;
        anchorClick(player, left, EquipmentSlot.HAND).callEvent();
        requireUnclaimed(anchorSpawn(player, left.getLocation()), "a late block-use denial cannot claim an anchor");
        deniedClick = null;

        deniedSpawn = left;
        anchorClick(player, left, EquipmentSlot.HAND).callEvent();
        var cancelled = anchorSpawn(player, left.getLocation());
        cancelled.callEvent();
        require(cancelled.isCancelled(), "protection cancelled the proposed spawn");
        deniedSpawn = null;
        requireUnclaimed(anchorSpawn(player, left.getLocation()), "a denied spawn consumes the click");

        anchorClick(player, left, EquipmentSlot.HAND).callEvent();
        redirectedSpawn = right.getLocation();
        requireUnclaimed(anchorSpawn(player, left.getLocation()), "redirecting spawn cannot substitute an adjacent anchor");
        redirectedSpawn = null;
        requireUnclaimed(anchorSpawn(player, right.getLocation()), "spawn without a click cannot claim a nearby anchor");

        anchorClick(player, left, EquipmentSlot.HAND).callEvent();
        Player differentConnection = actor(player.getUniqueId());
        requireUnclaimed(anchorSpawn(differentConnection, left.getLocation()), "a different connection cannot reuse a click");

        World otherWorld = Bukkit.getWorld("quota_test_remote");
        require(otherWorld != null, "a second loaded world is available");
        anchorClick(player, left, EquipmentSlot.HAND).callEvent();
        requireUnclaimed(anchorSpawn(player, new Location(otherWorld, left.getX(), left.getY(), left.getZ())),
                "matching coordinates in another world cannot claim the clicked anchor");
        require(BedsUtils.getRespawnPointUuid(left) == null && BedsUtils.getRespawnPointUuid(right) == null,
                "no denied or unmatched anchor acquired a registry ID");

        var offhand = anchorClick(player, right, EquipmentSlot.OFF_HAND);
        offhand.setUseItemInHand(Event.Result.DENY);
        offhand.callEvent();
        requireClaimed(anchorSpawn(player, right.getLocation()), "allowed block use can set spawn despite denied item use");
        String oldId = BedsUtils.getRespawnPointUuid(right);
        require(oldId != null && BedsUtils.getRespawnPointUuid(left) == null, "only the exact clicked anchor registered");

        anchorClick(player, right, EquipmentSlot.HAND).callEvent();
        right.setType(Material.AIR, false);
        var replaced = right.getState();
        chargedAnchor(right.getX());
        new BlockPlaceEvent(right, replaced, right.getRelative(BlockFace.DOWN), ItemStack.of(Material.RESPAWN_ANCHOR),
                player, true, EquipmentSlot.HAND).callEvent();
        requireUnclaimed(anchorSpawn(player, right.getLocation()), "an old click cannot claim a same-coordinate replacement");
        require(BedsUtils.getRespawnPointUuid(right) == null, "the replacement has no inherited UUID");
        anchorClick(player, right, EquipmentSlot.HAND).callEvent();
        requireClaimed(anchorSpawn(player, right.getLocation()), "a fresh click registers the replacement");
        String newId = BedsUtils.getRespawnPointUuid(right);
        require(newId != null && !newId.equals(oldId) && plugin.getPlayerBedStore().readOwnedPoint(player.getUniqueId(),
                oldId) == null, "the replacement has a fresh ID and the original ownership was cleared");
    }

    private void checkAtomicRegistration() throws Exception {
        Block bed = RegistrationQuotaProbe.placeBed(world, 344);
        Block anchor = chargedAnchor(348);
        var database = plugin.getDataFolder().toPath().resolve("respawn-points.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var statement = db.createStatement()) {
            statement.executeUpdate("CREATE TRIGGER deny_registration BEFORE INSERT ON player_beds WHEN NEW.player_uuid = '"
                    + player.getUniqueId() + "' BEGIN SELECT RAISE(ABORT, 'injected registration failure'); END");
            try {
                bedEnter(player, bed, BedRuleResult.ALLOWED).callEvent();
                anchorClick(player, anchor, EquipmentSlot.HAND).callEvent();
                requireClaimed(anchorSpawn(player, anchor.getLocation()), "a matched anchor keeps vanilla spawn suppressed");
                require(BedsUtils.getRespawnPointUuid(bed) == null && BedsUtils.getRespawnPointUuid(anchor) == null,
                        "a failed ownership write rolls back either registry binding");
            } finally {
                statement.executeUpdate("DROP TRIGGER deny_registration");
            }
        }
        bedEnter(player, bed, BedRuleResult.ALLOWED).callEvent();
        anchorClick(player, anchor, EquipmentSlot.HAND).callEvent();
        requireClaimed(anchorSpawn(player, anchor.getLocation()), "registration succeeds on retry");
        require(BedsUtils.getRespawnPointUuid(bed) != null && BedsUtils.getRespawnPointUuid(anchor) != null,
                "successful retries save both registry entries");
    }

    private void checkReplacementAfterCaptureFailure(boolean anchor, int x) throws Exception {
        Player oldOwner = actor(UUID.randomUUID());
        Player newOwner = actor(UUID.randomUUID());
        var store = plugin.getPlayerBedStore();
        Block point = anchor ? chargedAnchor(x) : RegistrationQuotaProbe.placeBed(world, x);
        Block placed = anchor ? point : point.getRelative(BlockFace.WEST);
        register(oldOwner, placed, anchor);
        String oldId = BedsUtils.getRespawnPointUuid(point);
        require(oldId != null, "the original point was registered");

        placed.setType(Material.AIR, false);
        point.setType(Material.AIR, false);
        var replaced = placed.getState();
        if (anchor) {
            chargedAnchor(x);
        } else {
            RegistrationQuotaProbe.placeBed(world, x);
        }
        var database = plugin.getDataFolder().toPath().resolve("respawn-points.db");
        String registry = anchor ? "respawn_anchors" : "bed_blocks";
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database); var statement = db.createStatement()) {
            statement.executeUpdate("ALTER TABLE " + registry + " RENAME TO unavailable_registry");
            try {
                new BlockPlaceEvent(placed, replaced, placed.getRelative(BlockFace.DOWN), ItemStack.of(placed.getType()),
                        newOwner, true, EquipmentSlot.HAND).callEvent();
            } finally {
                statement.executeUpdate("ALTER TABLE unavailable_registry RENAME TO " + registry);
            }
        }

        var old = store.readOwnedPoint(oldOwner.getUniqueId(), oldId);
        require(old != null && BedsUtils.verifyRespawnPoint(old, oldId) == BedsUtils.Presence.UNVERIFIABLE,
                "recovering registry reads does not revive the unconfirmed old binding");
        register(newOwner, placed, anchor);
        require(store.readOwnedPoint(newOwner.getUniqueId(), oldId) == null
                && BedsUtils.verifyRespawnPoint(old, oldId) == BedsUtils.Presence.UNVERIFIABLE,
                "registration cannot claim or replace the binding before the recovery pass");

        new BedDestroyedListener(plugin).retryDestroyedPoints();
        require(store.readOwnedPoint(oldOwner.getUniqueId(), oldId) == null
                && store.readPendingMessages(oldOwner.getUniqueId()).size() == 1,
                "recovering the captured position removes the old identity and queues a notice");
        register(newOwner, placed, anchor);
        String newId = BedsUtils.getRespawnPointUuid(point);
        require(newId != null && !oldId.equals(newId) && store.readOwnedPoint(newOwner.getUniqueId(), newId) != null,
                "registration after a successful retry binds a new identity");
    }

    private void register(Player actor, Block point, boolean anchor) {
        if (anchor) {
            anchorClick(actor, point, EquipmentSlot.HAND).callEvent();
            requireClaimed(anchorSpawn(actor, point.getLocation()), "a matched anchor suppresses vanilla spawn");
        } else {
            bedEnter(actor, point, BedRuleResult.ALLOWED).callEvent();
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void protectBed(PlayerBedEnterEvent event) {
        if (event.getBed().equals(deniedBed)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void protectClick(PlayerInteractEvent event) {
        if (deniedClick != null && deniedClick.equals(event.getClickedBlock())) {
            event.setUseInteractedBlock(Event.Result.DENY);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void manageSpawn(PlayerSetSpawnEvent event) {
        if (event.getLocation() != null && event.getLocation().getBlock().equals(deniedSpawn)) {
            event.setCancelled(true);
        }
        if (redirectedSpawn != null) {
            event.setLocation(redirectedSpawn);
        }
    }

    static PlayerBedEnterEvent bedEnter(Player player, Block bed, BedRuleResult sleep) {
        var enterAction = new BedEnterAction() {
            @Override public BedRuleResult canSleep() { return sleep; }
            @Override public BedRuleResult canSetSpawn() { return BedRuleResult.ALLOWED; }
            @Override public BedEnterProblem problem() { return null; }
            @Override public Component errorMessage() { return null; }
        };
        var result = sleep.success() ? PlayerBedEnterEvent.BedEnterResult.OK
                : PlayerBedEnterEvent.BedEnterResult.NOT_POSSIBLE_NOW;
        return new PlayerBedEnterEvent(player, bed, result, enterAction);
    }

    static PlayerInteractEvent anchorClick(Player player, Block anchor, EquipmentSlot hand) {
        return new PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, null, anchor, BlockFace.UP, hand);
    }

    static PlayerSetSpawnEvent anchorSpawn(Player player, Location location) {
        return new PlayerSetSpawnEvent(player, PlayerSetSpawnEvent.Cause.RESPAWN_ANCHOR, location,
                false, true, Component.empty());
    }

    static void chargeAnchor(Block block) {
        RespawnAnchor data = (RespawnAnchor) block.getBlockData();
        data.setCharges(1);
        block.setBlockData(data, false);
    }

    private static void requireUnclaimed(PlayerSetSpawnEvent event, String message) {
        event.callEvent();
        require(!event.isCancelled() && event.willNotifyPlayer(), message);
    }

    private static void requireClaimed(PlayerSetSpawnEvent event, String message) {
        event.callEvent();
        require(event.isCancelled() && !event.willNotifyPlayer(), message);
    }

    private Block chargedAnchor(int x) {
        Block block = RegistrationQuotaProbe.placeAnchor(world, x);
        chargeAnchor(block);
        return block;
    }

    private Player actor(UUID id) {
        var data = world.getPersistentDataContainer().getAdapterContext().newPersistentDataContainer();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[] {Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "RegistrationInteractionProbe";
                    case "getWorld" -> world;
                    case "getLocation" -> new Location(world, 336, 101, 0);
                    case "getPersistentDataContainer" -> data;
                    case "getEffectivePermissions" -> Set.of();
                    case "hasPermission" -> false;
                    case "sendMessage" -> {
                        messages.add(String.valueOf(args[0]));
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
