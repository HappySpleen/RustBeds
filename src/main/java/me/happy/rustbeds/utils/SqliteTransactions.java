package me.happy.rustbeds.utils;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.logging.Logger;

final class SqliteTransactions {
    private SqliteTransactions() {
    }

    static <T> T run(Connection db, Work<T> work, Runnable discard, Logger logger) throws SQLException {
        try {
            db.setAutoCommit(false);
        } catch (SQLException | RuntimeException | Error failure) {
            discard.run();
            throw failure;
        }
        T result;
        try {
            result = work.run();
            db.commit();
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                db.rollback();
            } catch (SQLException | RuntimeException | Error rollbackFailure) {
                discard.run();
                if (rollbackFailure != failure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
            restoreAutoCommit(db, discard, logger);
            throw failure;
        }
        restoreAutoCommit(db, discard, logger);
        return result;
    }

    private static void restoreAutoCommit(Connection db, Runnable discard, Logger logger) {
        // Re-enabling auto-commit can commit pending work.
        try {
            db.setAutoCommit(true);
        } catch (SQLException | RuntimeException exception) {
            discard.run();
            logger.warning("Could not restore auto-commit for respawn point database: " + exception.getMessage());
        }
    }

    @FunctionalInterface
    interface Work<T> {
        T run() throws SQLException;
    }
}
