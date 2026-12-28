package me.happy.rustbeds.utils;

import net.kyori.adventure.key.Key;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Persistent UUIDs for physical beds. Beds no longer have block entities in 26.2+.
 */
public final class BedBlockStore implements AutoCloseable {
    private final Connection connection;

    public BedBlockStore(File dataFolder) throws SQLException {
        connection = DriverManager.getConnection("jdbc:sqlite:" + new File(dataFolder, "respawn-points.db").getAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS bed_blocks (
                        world_key TEXT NOT NULL,
                        x INTEGER NOT NULL,
                        y INTEGER NOT NULL,
                        z INTEGER NOT NULL,
                        bed_uuid TEXT NOT NULL UNIQUE COLLATE NOCASE,
                        PRIMARY KEY (world_key, x, y, z)
                    )
                    """);
            for (String column : List.of("sleep_uses", "respawn_uses", "joint_uses", "legacy_joint_cap",
                    "sleep_count", "respawn_count")) {
                ensureColumn(statement, column, "INTEGER");
            }
            ensureColumn(statement, "wear_cleanup_mode", "TEXT");
            ensureColumn(statement, "wear_cleanup_player", "TEXT");
        } catch (SQLException exception) {
            try {
                connection.close();
            } catch (SQLException closeException) {
                exception.addSuppressed(closeException);
            }
            throw exception;
        }
    }

    private static void ensureColumn(Statement statement, String column, String type) throws SQLException {
        try (ResultSet columns = statement.executeQuery("PRAGMA table_info(bed_blocks)")) {
            while (columns.next()) {
                if (column.equals(columns.getString("name"))) {
                    return;
                }
            }
        }
        statement.executeUpdate("ALTER TABLE bed_blocks ADD COLUMN " + column + " " + type);
    }

    synchronized String readUuid(Block bedHead) throws SQLException {
        return readUuid(connection, bedHead);
    }

    static void bind(Connection db, Block bedHead, String uuid) throws SQLException {
        if (insert(db, bedHead.getWorld().key(), bedHead.getX(), bedHead.getY(), bedHead.getZ(), uuid) != 1) {
            throw new SQLException("Could not bind bed UUID at " + bedHead.getLocation());
        }
    }

    public enum StrawBedMode {
        SEPARATE, JOINT;

        static StrawBedMode from(ConfigurationSection config) {
            return valueOf(config.getString("straw-beds.usage-mode", "separate").trim().toUpperCase(Locale.ROOT));
        }
    }

    static void applyStrawBedMode(Connection db, ConfigurationSection config) throws SQLException {
        StrawBedMode mode = StrawBedMode.from(config);
        try (Statement statement = db.createStatement()) {
            // The old schema saved balances without their starting limits. Keep each known
            // balance as the Separate budget, and bound Joint by the smaller finite balance.
            statement.executeUpdate("""
                    UPDATE bed_blocks SET sleep_count = 0, respawn_count = 0,
                        legacy_joint_cap = CASE
                            WHEN sleep_uses >= 0 AND respawn_uses >= 0 THEN min(sleep_uses, respawn_uses)
                            WHEN sleep_uses >= 0 THEN sleep_uses
                            WHEN respawn_uses >= 0 THEN respawn_uses
                        END
                    WHERE sleep_count IS NULL AND (sleep_uses IS NOT NULL OR respawn_uses IS NOT NULL
                        OR EXISTS (SELECT 1 FROM player_beds
                            WHERE player_beds.bed_uuid = bed_blocks.bed_uuid COLLATE NOCASE
                                AND respawn_point_type = 'STRAW_BED'))
                    """);
        }
        // Capture a mode's starting budget once. Its lifetime counts already include
        // uses spent in the other mode, including while an action was unlimited.
        if (mode == StrawBedMode.JOINT) {
            try (PreparedStatement statement = db.prepareStatement("""
                    UPDATE bed_blocks SET joint_uses = CASE
                        WHEN legacy_joint_cap IS NULL THEN ?
                        WHEN ? = -1 THEN legacy_joint_cap
                        ELSE min(legacy_joint_cap, ?) END
                    WHERE sleep_count IS NOT NULL AND joint_uses IS NULL
                    """)) {
                int limit = config.getInt("straw-beds.joint-use-limit", -1);
                for (int index = 1; index <= 3; index++) {
                    statement.setInt(index, limit);
                }
                statement.executeUpdate();
            }
        } else {
            try (PreparedStatement statement = db.prepareStatement("""
                    UPDATE bed_blocks SET sleep_uses = coalesce(sleep_uses, ?), respawn_uses = coalesce(respawn_uses, ?)
                    WHERE sleep_count IS NOT NULL AND (sleep_uses IS NULL OR respawn_uses IS NULL)
                    """)) {
                statement.setInt(1, config.getInt("straw-beds.sleep-use-limit", -1));
                statement.setInt(2, config.getInt("straw-beds.respawn-use-limit", -1));
                statement.executeUpdate();
            }
        }
        try (PreparedStatement statement = db.prepareStatement("""
                UPDATE bed_blocks SET wear_cleanup_mode = NULL, wear_cleanup_player = NULL
                WHERE wear_cleanup_mode <> ?
                """)) {
            statement.setString(1, mode.name());
            statement.executeUpdate();
        }
    }

    static void initializeStrawBed(Connection db, String uuid, ConfigurationSection config) throws SQLException {
        StrawBedMode mode = StrawBedMode.from(config);
        try (PreparedStatement statement = db.prepareStatement("""
                UPDATE bed_blocks SET sleep_count = 0, respawn_count = 0,
                    sleep_uses = ?, respawn_uses = ?, joint_uses = ?
                WHERE bed_uuid = ? AND sleep_count IS NULL
                """)) {
            statement.setObject(1, mode == StrawBedMode.SEPARATE ? config.getInt("straw-beds.sleep-use-limit", -1) : null);
            statement.setObject(2, mode == StrawBedMode.SEPARATE ? config.getInt("straw-beds.respawn-use-limit", -1) : null);
            statement.setObject(3, mode == StrawBedMode.JOINT ? config.getInt("straw-beds.joint-use-limit", -1) : null);
            statement.setString(4, uuid);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not initialize Straw Bed uses for " + uuid);
            }
        }
    }

    public record StrawBedUses(int sleep, int respawn, StrawBedMode mode) {
        public StrawBedUses(int sleep, int respawn) {
            this(sleep, respawn, StrawBedMode.SEPARATE);
        }

        public boolean exhausted() {
            return sleep == 0 && respawn == 0;
        }
    }

    static StrawBedUses readStrawBedUses(Connection db, String uuid, StrawBedMode mode) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement("""
                SELECT sleep_uses, respawn_uses, joint_uses, sleep_count, respawn_count
                FROM bed_blocks WHERE bed_uuid = ? AND sleep_count IS NOT NULL
                """)) {
            statement.setString(1, uuid);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                long sleeps = rows.getLong(4);
                long respawns = rows.getLong(5);
                if (mode == StrawBedMode.JOINT) {
                    int joint = remaining(remaining(rows.getInt(3), sleeps), respawns);
                    return new StrawBedUses(joint, joint, mode);
                }
                return new StrawBedUses(remaining(rows.getInt(1), sleeps), remaining(rows.getInt(2), respawns));
            }
        }
    }

    private static int remaining(int budget, long used) {
        return budget == -1 ? -1 : (int) Math.max(0, budget - used);
    }

    static StrawBedUses spendStrawBedUse(Connection db, String uuid, StrawBedMode mode, boolean sleep, UUID player)
            throws SQLException {
        StrawBedUses before = readStrawBedUses(db, uuid, mode);
        if (before == null || (sleep ? before.sleep() : before.respawn()) == 0) {
            return null;
        }
        String column = sleep ? "sleep_count" : "respawn_count";
        try (PreparedStatement statement = db.prepareStatement("UPDATE bed_blocks SET " + column + " = "
                + column + " + 1 WHERE bed_uuid = ? AND " + column + " < " + Long.MAX_VALUE)) {
            statement.setString(1, uuid);
            statement.executeUpdate();
        }
        StrawBedUses after = readStrawBedUses(db, uuid, mode);
        if (after.exhausted()) {
            try (PreparedStatement statement = db.prepareStatement("""
                    UPDATE bed_blocks SET wear_cleanup_mode = ?, wear_cleanup_player = ? WHERE bed_uuid = ?
                    """)) {
                statement.setString(1, mode.name());
                statement.setString(2, player.toString());
                statement.setString(3, uuid);
                statement.executeUpdate();
            }
        }
        return after;
    }

    public record ExhaustedStrawBed(Key world, int x, int y, int z, String uuid, UUID player, StrawBedMode mode) {
    }

    public synchronized boolean hasStrawBeds(Key world) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM bed_blocks WHERE world_key = ? AND sleep_count IS NOT NULL LIMIT 1")) {
            statement.setString(1, world.asString());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    synchronized List<ExhaustedStrawBed> readExhaustedStrawBeds(StrawBedMode mode) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT world_key, x, y, z, bed_uuid, wear_cleanup_player FROM bed_blocks WHERE wear_cleanup_mode = ?
                """)) {
            statement.setString(1, mode.name());
            try (ResultSet rows = statement.executeQuery()) {
                List<ExhaustedStrawBed> mats = new ArrayList<>();
                while (rows.next()) {
                    mats.add(new ExhaustedStrawBed(Key.key(rows.getString(1)), rows.getInt(2), rows.getInt(3),
                            rows.getInt(4), rows.getString(5), UUID.fromString(rows.getString(6)), mode));
                }
                return mats;
            }
        }
    }

    synchronized void cancelWearCleanup(ExhaustedStrawBed mat) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE bed_blocks SET wear_cleanup_mode = NULL, wear_cleanup_player = NULL WHERE bed_uuid = ?
                    AND wear_cleanup_mode = ? AND wear_cleanup_player = ?
                """)) {
            statement.setString(1, mat.uuid());
            statement.setString(2, mat.mode().name());
            statement.setString(3, mat.player().toString());
            statement.executeUpdate();
        }
    }


    // The data fixer may call this from a chunk worker. Keep the statement small,
    // persist before conversion finishes, and never access the world under the database lock.
    public synchronized void bind(Key world, int x, int y, int z, String uuid) {
        try {
            if (insert(connection, world, x, y, z, uuid) == 0) {
                String saved = readUuid(connection, world.asString(), x, y, z);
                if (!uuid.equalsIgnoreCase(saved)) {
                    throw new SQLException("Legacy bed mapping conflicts at " + x + "," + y + "," + z
                            + " (position currently bound to " + saved + ")");
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Could not store bed UUID " + uuid + " in " + world, exception);
        }
    }

    private static int insert(Connection db, Key world, int x, int y, int z, String uuid) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement("""
                INSERT INTO bed_blocks (world_key, x, y, z, bed_uuid) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """)) {
            setPosition(statement, world.asString(), x, y, z);
            statement.setString(5, uuid);
            return statement.executeUpdate();
        }
    }

    static String readUuid(Connection db, Block bedHead) throws SQLException {
        return readUuid(db, RespawnPointPosition.of(bedHead, false));
    }

    static String readUuid(Connection db, RespawnPointPosition position) throws SQLException {
        return readUuid(db, position.world(), position.x(), position.y(), position.z());
    }

    private static String readUuid(Connection db, String world, int x, int y, int z) throws SQLException {
        try (PreparedStatement statement = db.prepareStatement("""
                SELECT bed_uuid FROM bed_blocks WHERE world_key = ? AND x = ? AND y = ? AND z = ?
                """)) {
            setPosition(statement, world, x, y, z);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private static void setPosition(PreparedStatement statement, String world, int x, int y, int z) throws SQLException {
        statement.setString(1, world);
        statement.setInt(2, x);
        statement.setInt(3, y);
        statement.setInt(4, z);
    }

    @Override
    public synchronized void close() throws SQLException {
        connection.close();
    }
}
