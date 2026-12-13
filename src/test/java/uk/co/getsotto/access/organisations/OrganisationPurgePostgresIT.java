package uk.co.getsotto.access.organisations;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.requests.RequestRetention;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient.Failure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static uk.co.getsotto.access.sotto.ConnectionApi.Lifecycle.*;

class OrganisationPurgePostgresIT {
    private static final PostgreSQLContainer PG = new PostgreSQLContainer(
            "postgres@sha256:07abc3f43c9395b0bdbbab36bc25ddb0e8d83cd4fcafb5fb7d6abe14ff156dd8");
    private static JdbcTemplate db;
    private static TransactionTemplate tx;
    private final String issuer = "https://" + UUID.randomUUID() + ".test";
    private final ConnectionApi api = mock(ConnectionApi.class);

    @BeforeAll
    static void migrate() {
        PG.start();
        var source = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(source).defaultSchema("access").target("6").load().migrate();
        source.setSchema("access");
        db = new JdbcTemplate(source);
        db.update("INSERT INTO organisation_connections (issuer, org_id) VALUES ('legacy', 'disconnected')");
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES ('legacy', 'disconnected', 'env', 'Payroll')");
        Flyway.configure().dataSource(source).defaultSchema("access").load().migrate();
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @AfterAll
    static void stop() { PG.stop(); }

    @Test
    void upgradeSchedulesPreviouslyDisconnectedOrganisationsWithoutACredential() throws Exception {
        when(api.lifecycle("disconnected")).thenReturn(PURGED);
        new OrganisationPurge("legacy", db, tx, api).checkDue();
        verify(api).lifecycle("disconnected");
        assertThat(db.queryForObject("SELECT count(*) FROM organisation_connections WHERE issuer = 'legacy'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM environment_publications WHERE issuer = 'legacy'", Integer.class)).isZero();
    }

    @Test
    void onlyFinalConfirmationCanPurgeAndAFailedCascadeCanResumeWithoutSotto() throws Exception {
        UUID removed = seed(issuer, "removed");
        UUID survivor = seed(issuer, "survivor");
        UUID otherIssuer = seed("other", "removed");
        var worker = new OrganisationPurge(issuer, db, tx, api);
        when(api.lifecycle("survivor")).thenReturn(CONNECTED);
        when(api.lifecycle("removed")).thenReturn(DISCONNECTED, DELETION_PENDING)
                .thenThrow(mock(Failure.class)).thenReturn(PURGED);
        for (int i = 0; i < 3; i++) {
            due("removed");
            worker.checkDue();
            assertRecords(issuer, "removed", removed, 1);
        }
        db.execute("""
                CREATE FUNCTION fail_cleanup() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'interrupted cleanup'; END $$
                """);
        db.execute("CREATE TRIGGER fail_cleanup BEFORE DELETE ON request_history FOR EACH ROW EXECUTE FUNCTION fail_cleanup()");
        try {
            due("removed");
            worker.checkDue();
            assertThat(db.queryForObject("""
                    SELECT purge_confirmed AND credential IS NULL AND active_attempt IS NULL FROM organisation_connections
                    WHERE issuer = ? AND org_id = 'removed'
                    """, Boolean.class, issuer)).isTrue();
            assertRecords(issuer, "removed", removed, 1);
            var connections = new OrganisationConnections(issuer, db, tx, mock(CredentialKeys.class), api, false);
            assertThat(connections.forMember("removed", new SottoIdentity(issuer, "owner")))
                    .isEqualTo(OrganisationConnections.State.FORBIDDEN);
            var attempt = db.queryForObject("SELECT attempt_id FROM connection_attempts WHERE issuer = ? AND org_id = 'removed'", UUID.class, issuer);
            assertThat(connections.resume(new OrganisationConnections.Attempt("removed", attempt)))
                    .isEqualTo(OrganisationConnections.State.RESTART);
        } finally {
            db.execute("DROP TRIGGER fail_cleanup ON request_history");
        }
        var offline = mock(ConnectionApi.class);
        var restarted = new OrganisationPurge(issuer, db, tx, offline);
        due("removed");
        restarted.checkDue();
        restarted.removeConfirmed("removed");
        restarted.removeConfirmed("survivor");
        verifyNoInteractions(offline);
        assertRecords(issuer, "removed", removed, 0);
        assertRecords(issuer, "survivor", survivor, 1);
        assertRecords("other", "removed", otherIssuer, 1);
    }

    @Test
    void waitingForRestoreSuppressesSetupAndPurgeAndSurvivesFailedRelease() throws Exception {
        UUID request = seed(issuer, "waiting");
        db.update("UPDATE access_requests SET grant_absent_attempt = ? WHERE id = ?", UUID.randomUUID(), request);
        db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ? AND org_id = 'waiting'", issuer);
        seed(issuer, "unaffected");
        db.update("DELETE FROM connection_attempts WHERE issuer = ? AND org_id = 'unaffected'", issuer);
        db.update("UPDATE organisation_connections SET next_lifecycle_check = NULL WHERE issuer = ? AND org_id = 'unaffected'", issuer);
        db.update("""
                INSERT INTO notification_preferences (issuer, org_id, user_id)
                VALUES (?, 'waiting', 'owner'), (?, 'unaffected', 'owner')
                """, issuer, issuer);
        var connections = new OrganisationConnections(issuer, db, tx, mock(CredentialKeys.class), api, false);
        var purge = new OrganisationPurge(issuer, db, tx, api);
        var retention = mock(RequestRetention.class);
        var worker = new OrganisationRestore(issuer, db, tx, api, retention, purge);
        var attempt = db.queryForObject("SELECT attempt_id FROM connection_attempts WHERE issuer = ? AND org_id = 'waiting'", UUID.class, issuer);
        var retry = db.queryForObject("SELECT retry_at FROM connection_attempts WHERE issuer = ? AND org_id = 'waiting'", Timestamp.class, issuer);
        connections.retryPending();
        purge.checkDue();
        assertThat(connections.resume(new OrganisationConnections.Attempt("waiting", attempt))).isEqualTo(OrganisationConnections.State.RESTART);
        assertThat(connections.forMember("waiting", new SottoIdentity(issuer, "owner"))).isEqualTo(OrganisationConnections.State.FORBIDDEN);
        verifyNoInteractions(api);
        assertThat(db.queryForObject("SELECT retry_at FROM connection_attempts WHERE issuer = ? AND org_id = 'waiting'", Timestamp.class, issuer)).isEqualTo(retry);

        when(api.redeem("new")).thenReturn(new ConnectionApi.Stage("waiting", UUID.randomUUID(), "new token"));
        assertThatThrownBy(() -> connections.stage("new")).isInstanceOf(OrganisationConnections.MetadataUnavailable.class);
        db.update("UPDATE organisation_connections SET next_lifecycle_check = NULL WHERE issuer = ?", issuer);
        when(api.lifecycle("waiting")).thenReturn(DELETION_PENDING, DISCONNECTED, DISCONNECTED);
        doThrow(new DataIntegrityViolationException("expiry interrupted")).doNothing()
                .when(retention).expireRestored("waiting");
        for (int i = 0; i < 2; i++) {
            db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ? AND org_id = 'waiting'", issuer);
            worker.checkDue();
            assertThat(db.queryForObject("SELECT count(*) FROM available_organisation_connections WHERE issuer = ? AND org_id = 'waiting'", Integer.class, issuer)).isZero();
            assertRecords(issuer, "waiting", request, 1);
        }
        db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ? AND org_id = 'waiting'", issuer);
        worker.checkDue();
        assertThat(db.queryForObject("SELECT credential IS NULL AND next_lifecycle_check IS NOT NULL FROM available_organisation_connections WHERE issuer = ? AND org_id = 'waiting'", Boolean.class, issuer)).isTrue();
        assertThat(db.queryForList("SELECT org_id FROM notification_preferences WHERE issuer = ?", String.class, issuer))
                .containsExactly("unaffected");
        assertThat(db.queryForObject("SELECT grant_absent_attempt IS NULL FROM access_requests WHERE id = ?",
                Boolean.class, request)).isTrue();
        verify(retention, times(2)).expireRestored("waiting");
    }

    @Test
    void anEarlierLookupCannotReleaseAnOrganisationAfterAnotherReplicaHasReclaimedIt() throws Exception {
        seed(issuer, "waiting");
        db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ?", issuer);
        var retention = mock(RequestRetention.class);
        var purge = new OrganisationPurge(issuer, db, tx, api);
        var worker = new OrganisationRestore(issuer, db, tx, api, retention, purge);
        when(api.lifecycle("waiting")).thenAnswer(call -> {
            // The first worker is still waiting for its reply when the second lease becomes due.
            db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ?", issuer);
            worker.checkDue();
            return CONNECTED;
        }).thenReturn(DELETION_PENDING);
        worker.checkDue();
        assertThat(db.queryForObject("SELECT count(*) FROM available_organisation_connections WHERE issuer = ?", Integer.class, issuer)).isZero();
        verifyNoInteractions(retention);
    }

    @EnableScheduling
    static class Scheduling {}

    @Test
    void scheduledPurgeFinishesWhileARestoreLookupIsBlocked() throws Exception {
        seed(issuer, "restoring");
        db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE issuer = ?", issuer);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(api.lifecycle("restoring")).thenAnswer(call -> {
            started.countDown();
            release.await();
            return DELETION_PENDING;
        });
        var purge = new OrganisationPurge(issuer, db, tx, api);
        var restore = new OrganisationRestore(issuer, db, tx, api, mock(RequestRetention.class), purge);
        try (var app = new AnnotationConfigApplicationContext()) {
            TestPropertyValues.of("access.connections.enabled=true").applyTo(app);
            app.register(Scheduling.class);
            app.registerBean("organisationLifecycleScheduler", ThreadPoolTaskScheduler.class,
                    new ConnectionConfiguration()::organisationLifecycleScheduler);
            app.registerBean(OrganisationPurge.class, () -> purge);
            app.registerBean(OrganisationRestore.class, () -> restore);
            app.refresh();
            try {
                assertThat(started.await(20, TimeUnit.SECONDS)).as("restore entered the signed lookup").isTrue();
                UUID request = seed(issuer, "removed");
                OrganisationPurge.confirm(db, issuer, "removed");
                await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertRecords(issuer, "removed", request, 0));
            } finally {
                release.countDown();
            }
        }
    }

    @EnableTransactionManagement
    static class Transactions {}

    @Test
    void aSetupAlreadyRedeemedCannotRecreateAPurgedOrganisation() throws Exception {
        UUID removed = seed(issuer, "team");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stage = new ConnectionApi.Stage("team", UUID.randomUUID(), "fixture");
        when(api.redeem("handoff")).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return stage;
        });
        when(api.lifecycle("team")).thenReturn(PURGED);
        var keys = mock(CredentialKeys.class);
        when(keys.seal(issuer, "team", stage.attempt(), stage.token())).thenReturn(new CredentialKeys.Sealed("key", new byte[]{1}));
        var worker = new OrganisationPurge(issuer, db, tx, api);
        try (var app = new AnnotationConfigApplicationContext(); var threads = Executors.newFixedThreadPool(2)) {
            app.register(Transactions.class);
            app.registerBean(DataSourceTransactionManager.class, () -> (DataSourceTransactionManager) tx.getTransactionManager());
            app.registerBean(OrganisationConnections.class, () -> new OrganisationConnections(issuer, db, tx, keys, api, false));
            app.refresh();
            var setup = threads.submit(() -> app.getBean(OrganisationConnections.class).stage("handoff"));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                var purge = threads.submit(worker::checkDue);
                try {
                    await().atMost(Duration.ofSeconds(8)).until(() -> purge.isDone() || db.queryForObject(
                            "SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT granted)", Boolean.class));
                } finally {
                    release.countDown();
                }
                setup.get(10, TimeUnit.SECONDS);
                purge.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertRecords(issuer, "team", removed, 0);
    }

    private void due(String org) {
        db.update("UPDATE organisation_connections SET next_lifecycle_check = now() WHERE issuer = ? AND org_id = ?", issuer, org);
    }

    private UUID seed(String instance, String org) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO organisation_connections (issuer, org_id, connection_id, active_attempt, key_id, credential, next_lifecycle_check)
                VALUES (?, ?, gen_random_uuid(), gen_random_uuid(), 'active', decode('01','hex'), now())
                """, instance, org);
        db.update("""
                INSERT INTO connection_attempts (issuer, org_id, attempt_id, key_id, credential)
                VALUES (?, ?, gen_random_uuid(), 'staged', decode('02','hex'))
                """, instance, org);
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, 'env', 'Payments')", instance, org);
        db.update("""
                INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, reason, state)
                VALUES (?, ?, ?, 'env', 'member', 'Payments', 'private reason', 'Pending')
                """, id, instance, org);
        db.update("INSERT INTO request_history (request_id, state, actor_id) VALUES (?, 'Pending', 'member')", id);
        return id;
    }

    private void assertRecords(String instance, String org, UUID request, int expected) {
        for (String table : List.of("organisation_connections", "connection_attempts", "environment_publications", "access_requests")) {
            assertThat(db.queryForObject("SELECT count(*) FROM " + table + " WHERE issuer = ? AND org_id = ?", Integer.class, instance, org))
                    .as(table).isEqualTo(expected);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM request_history WHERE request_id = ?", Integer.class, request)).isEqualTo(expected);
    }
}
