package dev.settle.core.db;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.Set;
import org.springframework.transaction.TransactionSystemException;

/**
 * Tells "not now" from "not ever". After a temporary failure nothing was wrong with the request and
 * its transaction was rolled back, so the same request may succeed a moment later. A broken rule, a
 * bad value or a missing table is not temporary.
 */
public final class TemporaryDatabaseFailure {

    static final String LOCK_NOT_AVAILABLE = "55P03";

    private static final Set<String> STATES = Set.of(
            LOCK_NOT_AVAILABLE,
            "57014",            // statement timeout
            "40001", "40P01",   // serialization failure or deadlock, after TransactionRunner's retries
            "53300",            // too many connections
            "57P01", "57P02", "57P03", // the server is stopping or starting
            "25P03", "25P04");  // the session was idle in a transaction, or the transaction took too long

    private TemporaryDatabaseFailure() {}

    public static boolean is(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLTransientConnectionException) {
                return true; // no connection became free in time
            }
            if (t instanceof TransactionSystemException) {
                return true; // the commit or rollback itself failed: the connection is gone
            }
            if (t instanceof SQLException sql && sql.getSQLState() != null
                    && (STATES.contains(sql.getSQLState()) || sql.getSQLState().startsWith("08"))) { // 08: connection lost
                return true;
            }
        }
        return false;
    }

    public static boolean isLockTimeout(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && LOCK_NOT_AVAILABLE.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
