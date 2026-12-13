package uk.co.getsotto.access.organisations;

import java.sql.ResultSet;
import java.sql.Timestamp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.requests.RequestRetention;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class OrganisationRestore {
    private static final Logger LOG = LoggerFactory.getLogger(OrganisationRestore.class);
    private final String issuer;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ConnectionApi sotto;
    private final RequestRetention retention;
    private final OrganisationPurge purge;

    OrganisationRestore(@Value("${access.sotto.issuer}") String issuer, JdbcTemplate db, TransactionTemplate transaction,
            ConnectionApi sotto, RequestRetention retention, OrganisationPurge purge) {
        this.issuer = issuer;
        this.db = db;
        this.transaction = transaction;
        this.sotto = sotto;
        this.retention = retention;
        this.purge = purge;
    }

    private record Claim(String org, Timestamp retry, boolean confirmed) {}

    @Scheduled(scheduler = "organisationLifecycleScheduler", fixedDelay = 10_000, initialDelay = 5000)
    void checkDue() {
        for (int i = 0; i < 16; i++) {
            Claim claim = db.query("""
                    WITH due AS (
                        SELECT org_id FROM organisation_connections WHERE issuer = ? AND restore_check_at <= now()
                        ORDER BY restore_check_at, org_id LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    UPDATE organisation_connections c SET restore_check_at = now() + interval '1 minute'
                    FROM due WHERE c.issuer = ? AND c.org_id = due.org_id
                    RETURNING c.org_id, c.restore_check_at, c.purge_confirmed
                    """, rs -> rs.next() ? new Claim(rs.getString(1), rs.getTimestamp(2), rs.getBoolean(3)) : null, issuer, issuer);
            if (claim == null) return;
            try {
                if (claim.confirmed()) {
                    purge.removeConfirmed(claim.org());
                    continue;
                }
                var status = sotto.lifecycle(claim.org());
                switch (status) {
                    case PURGED -> {
                        OrganisationPurge.confirm(db, issuer, claim.org());
                        purge.removeConfirmed(claim.org());
                    }
                    case CONNECTED, DISCONNECTED -> release(claim, status);
                    case DELETION_PENDING -> { /* Wait for recovery or a final purge receipt. */ }
                }
            } catch (Failure | DataAccessException | TransactionException failure) {
                LOG.warn("Restore verification deferred for {}", claim.org());
            }
        }
    }

    private void release(Claim claim, ConnectionApi.Lifecycle status) {
        transaction.executeWithoutResult(tx -> {
            // Another replica may have reclaimed this organisation during the signed lookup.
            boolean owned = db.query("""
                    SELECT 1 FROM organisation_connections
                    WHERE issuer = ? AND org_id = ? AND restore_check_at = ? AND NOT purge_confirmed FOR UPDATE
                    """, (ResultSet rs) -> rs.next(), issuer, claim.org(), claim.retry());
            if (!owned) return;
            retention.expireRestored(claim.org());
            // An archived opt-in may predate a later withdrawal. Require fresh consent after recovery.
            db.update("DELETE FROM notification_preferences WHERE issuer = ? AND org_id = ?", issuer, claim.org());
            db.update("UPDATE access_requests SET grant_absent_attempt = NULL WHERE issuer = ? AND org_id = ? AND grant_absent_attempt IS NOT NULL",
                    issuer, claim.org());
            if (status == ConnectionApi.Lifecycle.DISCONNECTED) {
                db.update("""
                        UPDATE organisation_connections SET connection_id = NULL, active_attempt = NULL,
                            key_id = NULL, credential = NULL WHERE issuer = ? AND org_id = ?
                        """, issuer, claim.org());
            }
            // Signed status establishes a prior link even when the archive predates local verification.
            db.update("""
                    UPDATE organisation_connections SET restore_check_at = NULL,
                        next_lifecycle_check = coalesce(next_lifecycle_check, now())
                    WHERE issuer = ? AND org_id = ?
                    """, issuer, claim.org());
        });
    }
}
