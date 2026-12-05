package me.happy.rustbeds.utils;

import net.kyori.adventure.key.Key;
import org.bukkit.block.Block;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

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
        } catch (SQLException exception) {
            try {
                connection.close();
            } catch (SQLException closeException) {
                exception.addSuppressed(closeException);
            }
            throw exception;
        }
    }

    synchronized String readUuid(Block bedHead) throws SQLException {
        return readUuid(connection, bedHead);
    }

    static void bind(Connection db, Block bedHead, String uuid) throws SQLException {
        if (insert(db, bedHead.getWorld().key(), bedHead.getX(), bedHead.getY(), bedHead.getZ(), uuid) != 1) {
            throw new SQLException("Could not bind bed UUID at " + bedHead.getLocation());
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
