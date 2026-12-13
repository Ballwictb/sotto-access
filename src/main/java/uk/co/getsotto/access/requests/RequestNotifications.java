package uk.co.getsotto.access.requests;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.organisations.OrganisationConnections.Member;

@Service
@ConditionalOnProperty(name = "access.connections.enabled", havingValue = "true")
class RequestNotifications {
    private static final int PAGE_SIZE = 12;

    record Notice(UUID request, String state, Instant at) {}
    record Inbox(boolean enabled, List<Notice> notices, boolean hasNext) {}
    private record Viewer(Member member, boolean reviewer) {}

    private final OrganisationConnections connections;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;

    RequestNotifications(OrganisationConnections connections, JdbcTemplate db, TransactionTemplate transaction) {
        this.connections = connections;
        this.db = db;
        this.transaction = transaction;
    }

    Inbox inbox(SottoIdentity actor, String org, int page) {
        var viewer = viewer(actor, org);
        var member = viewer.member();
        return transaction.execute(tx -> {
            connections.lockActive(member);
            // Derive notices from immutable, committed events. There is no delivery record to replay.
            return db.query("""
                    SELECT notice.request_id, notice.state, notice.recorded_at
                    FROM notification_preferences p
                    LEFT JOIN LATERAL (
                        SELECT h.request_id, h.state, h.recorded_at, h.id
                        FROM access_requests r JOIN request_history h ON h.request_id = r.id
                        WHERE r.issuer = p.issuer AND r.org_id = p.org_id AND h.recorded_at >= p.enabled_since
                          AND ((r.requester_id = p.user_id AND h.state IN ('Approved', 'Declined'))
                            OR (? AND r.requester_id <> p.user_id AND h.state = 'Pending' AND r.state = 'Pending'))
                        ORDER BY h.recorded_at DESC, h.id DESC LIMIT ? OFFSET ?
                    ) notice ON true
                    WHERE p.issuer = ? AND p.org_id = ? AND p.user_id = ?
                    ORDER BY notice.recorded_at DESC, notice.id DESC
                    """, rs -> {
                if (!rs.next()) return new Inbox(false, List.of(), false);
                var notices = new ArrayList<Notice>();
                do {
                    UUID request = rs.getObject(1, UUID.class);
                    if (request != null) notices.add(new Notice(request, rs.getString(2), rs.getTimestamp(3).toInstant()));
                } while (rs.next());
                return new Inbox(true, notices.stream().limit(PAGE_SIZE).toList(), notices.size() > PAGE_SIZE);
            }, viewer.reviewer(), PAGE_SIZE + 1, (page - 1L) * PAGE_SIZE,
                    member.issuer(), member.org(), actor.userId());
        });
    }

    void setEnabled(SottoIdentity actor, String org, boolean enabled) {
        if (!enabled) {
            // Consent withdrawal only deletes the signed-in actor's setting. It needs no upstream lookup.
            db.update("DELETE FROM notification_preferences WHERE issuer = ? AND org_id = ? AND user_id = ?",
                    actor.issuer(), org, actor.userId());
            return;
        }
        var member = viewer(actor, org).member();
        transaction.executeWithoutResult(tx -> {
            connections.lockActive(member);
            db.update("""
                    INSERT INTO notification_preferences (issuer, org_id, user_id) VALUES (?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """, member.issuer(), member.org(), actor.userId());
        });
    }

    private Viewer viewer(SottoIdentity actor, String org) {
        var member = connections.requireMember(org, actor);
        boolean reviewer = member.scope().role().isAdminOrOwner();
        if (!connections.cloudPolicyEnabled()) return new Viewer(member, reviewer);
        var policy = connections.eligibility(org, actor, member.activeAttempt());
        if (!policy.readHistory()) throw new AccessRequests.EligibilityDenied();
        return new Viewer(member, reviewer && policy.review());
    }
}
