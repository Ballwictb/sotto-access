package uk.co.getsotto.access.requests;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.GrantCheck;
import uk.co.getsotto.access.sotto.ConnectionApi.GrantStatus;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RequestReconciliation {
    private static final Logger LOG = LoggerFactory.getLogger(RequestReconciliation.class);
    private static final int BATCH_SIZE = 16;
    private final JdbcTemplate db;
    private final OrganisationConnections connections;
    private final Clock clock;
    private final String issuer;
    private final Duration interval;

    RequestReconciliation(JdbcTemplate db, OrganisationConnections connections, Clock clock,
            @Value("${access.sotto.issuer}") String issuer, @Value("${access.reconciliation.interval:1m}") Duration interval) {
        if (interval.compareTo(Duration.ofSeconds(1)) < 0) throw new IllegalArgumentException("Check interval must be at least one second");
        this.db = db;
        this.connections = connections;
        this.clock = clock;
        this.issuer = issuer;
        this.interval = interval;
    }

    private record Claim(UUID id, String org, String env, String requester, Instant due, Timestamp nextCheck, boolean approved) {}

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void checkDue() {
        Instant cutoff = clock.instant();
        Duration oldest = Duration.ZERO;
        int unavailable = 0;
        int checked = 0;
        while (checked < BATCH_SIZE) {
            Claim claim = claim(cutoff);
            if (claim == null) break;
            checked++;
            Duration delay = Duration.between(claim.due(), cutoff);
            if (delay.compareTo(oldest) > 0) oldest = delay;
            try {
                var check = connections.checkGrant(claim.org(), claim.env(), claim.requester());
                if (check.status() == GrantStatus.ABSENT) {
                    if (claim.approved()) recordMissingGrant(claim, check);
                } else {
                    record(claim, check);
                }
            } catch (OrganisationConnections.MetadataUnavailable | AccessDeniedException failure) {
                unavailable++;
            }
        }
        if (checked > 0) LOG.debug("Checked {} open requests in {} ms", checked, Duration.between(cutoff, clock.instant()).toMillis());
        if (unavailable > 0 || oldest.compareTo(interval) >= 0) {
            LOG.warn("Request reconciliation: {} unavailable checks, oldest check {} seconds overdue", unavailable, oldest.toSeconds());
        }
    }

    private Claim claim(Instant cutoff) {
        // Commit each deadline before contacting Sotto. A restart retries after that deadline.
        return db.query("""
                WITH due AS (
                    SELECT r.id, r.next_check_at FROM access_requests r JOIN available_organisation_connections c USING (issuer, org_id)
                    WHERE r.issuer = ? AND c.active_attempt IS NOT NULL AND r.state IN ('Pending', 'Approved')
                        AND r.next_check_at <= ?
                    ORDER BY r.next_check_at, r.id LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                )
                UPDATE access_requests r SET next_check_at = ?, grant_absent_attempt = NULL FROM due WHERE r.id = due.id
                RETURNING r.id, r.org_id, r.env_id, r.requester_id, due.next_check_at, r.next_check_at, r.state = 'Approved'
                """, rs -> rs.next() ? new Claim(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getTimestamp(6), rs.getBoolean(7)) : null,
                issuer, Timestamp.from(cutoff), Timestamp.from(clock.instant().plus(interval)));
    }

    private void recordMissingGrant(Claim claim, GrantCheck check) {
        db.update("""
                WITH active AS (
                    SELECT 1 FROM available_organisation_connections
                    WHERE issuer = ? AND org_id = ? AND active_attempt = ? FOR SHARE
                )
                UPDATE access_requests SET grant_absent_attempt = ?
                WHERE id = ? AND next_check_at = ? AND state = 'Approved' AND EXISTS (SELECT FROM active)
                """, issuer, claim.org(), check.activeAttempt(), check.activeAttempt(), claim.id(), claim.nextCheck());
    }

    private void record(Claim claim, GrantCheck check) {
        // A later claim or a replacement credential invalidates this observation. The update
        // evaluates the winning request state under its row lock and appends exactly one event.
        db.update("""
                WITH active AS (
                    SELECT 1 FROM available_organisation_connections WHERE issuer = ? AND org_id = ? AND active_attempt = ? FOR SHARE
                ), changed AS (
                    UPDATE access_requests
                    SET state = CASE WHEN ? THEN 'Closed' WHEN state = 'Approved' THEN 'Fulfilled' ELSE 'Access already granted' END
                    WHERE id = ? AND next_check_at = ? AND state IN ('Pending', 'Approved') AND EXISTS (SELECT FROM active)
                    RETURNING id, state
                )
                INSERT INTO request_history (request_id, state, recorded_at, closure_reason)
                SELECT id, state, ?, CASE WHEN state = 'Closed' THEN 'Requester is no longer a member.' END FROM changed
                """, issuer, claim.org(), check.activeAttempt(), check.status() == GrantStatus.REQUESTER_LEFT,
                claim.id(), claim.nextCheck(), Timestamp.from(clock.instant()));
    }
}
