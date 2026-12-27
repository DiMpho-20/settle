package dev.settle.core.idempotency;

import dev.settle.core.db.TransactionRunner;
import java.sql.SQLException;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Executes a request at most once per (scope, key) and replays the stored response thereafter
 * (invariant P2). See docs/design/payments-api.md for the full semantics.
 */
@Service
public class IdempotencyService {

    static final Duration IN_FLIGHT_WAIT = Duration.ofSeconds(2);

    private final JdbcClient jdbc;
    private final TransactionRunner tx;

    public IdempotencyService(JdbcClient jdbc, TransactionRunner tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    /** How {@code fingerprint} is calculated now. Keys stored before V14 are version 1. */
    private static final int FINGERPRINT_VERSION = 2;

    /** For callers that never stored a key with an older fingerprint. */
    public StoredResponse execute(String scope, String key, String fingerprint, Supplier<StoredResponse> work) {
        return execute(scope, key, fingerprint, fingerprint, work);
    }

    /**
     * Runs {@code work} inside the same transaction as the key insert, unless the key already
     * exists, in which case the stored response is returned (or the request is rejected if its
     * fingerprint differs). If {@code work} throws, nothing is stored and the key stays free.
     * {@code legacyFingerprint} is the same request's fingerprint as it was calculated before V14.
     */
    public StoredResponse execute(String scope, String key, String fingerprint, String legacyFingerprint,
                                  Supplier<StoredResponse> work) {
        try {
            return tx.run(status -> {
                // Bounded wait if another transaction holds an uncommitted row for this key.
                jdbc.sql("SET LOCAL lock_timeout = '" + IN_FLIGHT_WAIT.toMillis() + "ms'").update();
                int inserted = jdbc.sql("""
                                INSERT INTO idempotency_key (scope, idempotency_key, fingerprint, fingerprint_version)
                                VALUES (?, ?, ?, ?)
                                ON CONFLICT (scope, idempotency_key) DO NOTHING
                                """)
                        .params(scope, key, fingerprint, FINGERPRINT_VERSION)
                        .update();
                jdbc.sql("SET LOCAL lock_timeout = 0").update();

                if (inserted == 0) {
                    return replay(scope, key, fingerprint, legacyFingerprint);
                }
                StoredResponse response = work.get();
                jdbc.sql("""
                                UPDATE idempotency_key
                                   SET response_status = ?, response_body = ?, resource_id = ?, completed_at = now()
                                 WHERE scope = ? AND idempotency_key = ?
                                """)
                        .params(response.status(), response.body(), response.resourceId(), scope, key)
                        .update();
                return response;
            });
        } catch (RuntimeException e) {
            if (isLockTimeout(e)) {
                throw new IdempotencyInProgressException(key, e);
            }
            throw e;
        }
    }

    private StoredResponse replay(String scope, String key, String fingerprint, String legacyFingerprint) {
        return jdbc.sql("""
                        SELECT fingerprint, fingerprint_version, response_status, response_body, resource_id
                          FROM idempotency_key WHERE scope = ? AND idempotency_key = ?
                        """)
                .params(scope, key)
                .query((rs, row) -> {
                    String expected = rs.getInt("fingerprint_version") == 1 ? legacyFingerprint : fingerprint;
                    if (!expected.equals(rs.getString("fingerprint"))) {
                        throw new IdempotencyKeyReusedException(key);
                    }
                    return new StoredResponse(rs.getInt("response_status"), rs.getString("response_body"),
                            rs.getString("resource_id"), true);
                })
                .single();
    }

    private static boolean isLockTimeout(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
