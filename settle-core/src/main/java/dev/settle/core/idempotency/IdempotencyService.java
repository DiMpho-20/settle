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

    /**
     * Runs {@code work} inside the same transaction as the key insert, unless the key already
     * exists, in which case the stored response is returned (or the request is rejected if its
     * fingerprint differs). If {@code work} throws, nothing is stored and the key stays free.
     */
    public StoredResponse execute(String scope, String key, String fingerprint, Supplier<StoredResponse> work) {
        try {
            return tx.run(status -> {
                // Bounded wait if another transaction holds an uncommitted row for this key.
                jdbc.sql("SET LOCAL lock_timeout = '" + IN_FLIGHT_WAIT.toMillis() + "ms'").update();
                int inserted = jdbc.sql("""
                                INSERT INTO idempotency_key (scope, idempotency_key, fingerprint)
                                VALUES (?, ?, ?)
                                ON CONFLICT (scope, idempotency_key) DO NOTHING
                                """)
                        .params(scope, key, fingerprint)
                        .update();
                jdbc.sql("SET LOCAL lock_timeout = 0").update();

                if (inserted == 0) {
                    return replay(scope, key, fingerprint);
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

    private StoredResponse replay(String scope, String key, String fingerprint) {
        return jdbc.sql("""
                        SELECT fingerprint, response_status, response_body, resource_id
                          FROM idempotency_key WHERE scope = ? AND idempotency_key = ?
                        """)
                .params(scope, key)
                .query((rs, row) -> {
                    if (!fingerprint.equals(rs.getString("fingerprint"))) {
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
