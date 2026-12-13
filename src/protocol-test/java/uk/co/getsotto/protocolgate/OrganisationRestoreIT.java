package uk.co.getsotto.protocolgate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;
import uk.co.getsotto.access.organisations.OrganisationConnections;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.access.organisations.OrganisationConnections.State.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

class OrganisationRestoreIT {
    @Test
    void verifiesAnArchivedDatabaseOneOrganisationAtATimeAcrossRestart(@TempDir Path directory) throws Exception {
        Path keys = keyring(directory);
        try (var pg = postgres(); var browser = FIXTURE.httpClient()) {
            pg.start();
            Owner owner = login(browser, "fixture-alice");
            String removed = createOrg(browser, owner);
            String survivor = createOrg(browser, owner);
            String unknown = createOrg(browser, owner);
            Owner otherOwner = login(browser, "fixture-bob");
            String disconnected = createOrg(browser, otherOwner);
            OrganisationConnections.Attempt pending;
            try (var app = start(pg, keys)) {
                var connections = app.getBean(OrganisationConnections.class);
                for (String org : new String[]{removed, survivor}) {
                    assertThat(connections.resume(connections.stage(handoff(browser, owner, org, "enable")))).isEqualTo(ACTIVE);
                }
                assertThat(connections.resume(connections.stage(handoff(browser, otherOwner, disconnected, "enable")))).isEqualTo(ACTIVE);
                pending = connections.stage(handoff(browser, owner, unknown, "enable"));
                assertThatThrownBy(() -> app.getBean(ConnectionApi.class).lifecycle(unknown))
                        .isInstanceOfSatisfying(SottoClient.Failure.class, f -> assertThat(f.kind()).isEqualTo(SottoClient.Kind.NOT_FOUND));
            }
            var source = database(pg, "sotto_access");
            seed(source, removed, 1, "Deleted catalogue");
            seed(source, survivor, 257, "Surviving catalogue");
            source.update("INSERT INTO notification_preferences (issuer, org_id, user_id) VALUES (?, ?, ?)",
                    owner.identity().issuer(), survivor, owner.identity().userId());
            ConnectionBinding archivedBinding = connectionBinding(source, survivor);
            seed(source, unknown, 1, "Pending catalogue");
            seed(source, disconnected, 1, "Disconnected catalogue");
            source.update("UPDATE connection_attempts SET retry_at = 'epoch' WHERE org_id = ?", unknown);
            run(pg, "pg_dump", "-U", "sotto_access", "-d", "sotto_access", "-Fc", "-n", "access", "-f", "/tmp/access.dump");

            call(browser, SOTTO.resolve("/orgs/" + removed + "/deletion"), "POST", owner.cookie(),
                    "{\"confirm_org_id\":\"" + removed + "\",\"acknowledge_subscription_cancellation\":true}", 202);
            OrganisationPurgeIT.completeFixtureDeletion(removed);
            call(browser, SOTTO.resolve(API + disconnected + "/connection"), "DELETE", otherOwner.cookie(), null, 204);
            run(pg, "createdb", "-U", "postgres", "-T", "template0", "recovered");
            run(pg, "psql", "-X", "-U", "postgres", "-d", "recovered", "-c",
                    "REVOKE ALL ON DATABASE recovered FROM PUBLIC; GRANT CONNECT ON DATABASE recovered TO sotto_access; "
                    + "REVOKE ALL ON SCHEMA public FROM PUBLIC; CREATE SCHEMA access AUTHORIZATION sotto_access");
            pg.copyFileToContainer(MountableFile.forHostPath("scripts/restore-access-backup", 0755), "/tmp/restore-access-backup");
            var db = database(pg, "recovered");
            // A schema with no tables can still contain an object that should stay outside the import.
            db.execute("CREATE DOMAIN access.recovery_marker AS text");
            var occupied = pg.execInContainer("env", "PGUSER=sotto_access", "PGDATABASE=recovered",
                    "/tmp/restore-access-backup", "/tmp/access.dump");
            assertThat(occupied.getExitCode()).isNotZero();
            assertThat(occupied.getStderr()).contains("Use an empty access schema in the recovery database");
            assertThat(db.queryForObject("""
                    SELECT to_regtype('access.recovery_marker') IS NOT NULL
                       AND to_regclass('access.organisation_connections') IS NULL
                    """, Boolean.class)).isTrue();
            db.execute("DROP DOMAIN access.recovery_marker");
            if (Boolean.getBoolean("sotto.protocol.cloud-restore")) {
                CloudArchiveFixture.restore(pg, directory);
            } else {
                run(pg, "env", "PGUSER=sotto_access", "PGDATABASE=recovered", "/tmp/restore-access-backup", "/tmp/access.dump");
            }

            assertThat(db.queryForObject("SELECT count(*) FROM organisation_connections WHERE restore_check_at IS NOT NULL", Integer.class))
                    .isEqualTo(4);
            pg.copyFileToContainer(MountableFile.forHostPath("scripts/cloud-pilot-status.sql"), "/tmp/cloud-pilot-status.sql");
            String status = run(pg, "psql", "-X", "-q", "--csv", "-v", "ON_ERROR_STOP=1", "-U", "sotto_access",
                    "-d", "recovered", "-f", "/tmp/cloud-pilot-status.sql");
            assertThat(status).contains("guarded_organisations,due_restore_checks,confirmed_purges_remaining,due_lifecycle_checks\n4,4,0,0")
                    .doesNotContain(removed, survivor, unknown, disconnected, "Surviving catalogue", "recent", "expired");
            // Hold the survivor behind its durable deadline while the first process handles the other two.
            db.update("UPDATE organisation_connections SET restore_check_at = 'infinity' WHERE org_id = ?", survivor);
            try (var app = startRecovery(pg, keys)) {
                var connections = app.getBean(OrganisationConnections.class);
                await().atMost(Duration.ofSeconds(45)).until(() -> count(db, "organisation_connections", removed) == 0
                        && count(db, "available_organisation_connections", disconnected) == 1 && awaitingRetry(db, unknown));
                assertThat(db.queryForObject("""
                        SELECT num_nonnulls(active_attempt, connection_id, key_id, credential)
                        FROM organisation_connections WHERE org_id = ?
                        """, Integer.class, disconnected)).isZero();
                assertThat(count(db, "access_requests", disconnected)).isOne();
                assertThat(connections.forMember(disconnected, otherOwner.identity())).isEqualTo(FORBIDDEN);
                assertThat(connections.forMember(survivor, owner.identity())).isEqualTo(FORBIDDEN);
                assertThat(count(db, "access_requests", survivor)).isEqualTo(258);
                assertThat(count(db, "notification_preferences", survivor)).isOne();
                assertThat(count(db, "access_requests", removed)).isZero();
                assertThat(count(db, "environment_publications", removed)).isZero();
                assertThat(db.queryForObject("SELECT retry_at = 'epoch' FROM connection_attempts WHERE org_id = ?", Boolean.class, unknown)).isTrue();
                assertThat(count(db, "access_requests", unknown)).isEqualTo(2);
                // The live credential changes while this snapshot is still guarded.
                var api = app.getBean(ConnectionApi.class);
                var rotation = api.redeem(handoff(browser, owner, survivor, "rotate"));
                api.verify(rotation.attempt(), rotation.token());
                api.confirm(rotation.attempt(), rotation.token());
            }

            db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE org_id = ?", survivor);
            try (var app = startRecovery(pg, keys)) {
                var connections = app.getBean(OrganisationConnections.class);
                await().atMost(Duration.ofSeconds(45)).until(() -> count(db, "available_organisation_connections", survivor) == 1);
                assertThat(count(db, "access_requests", survivor)).isOne();
                assertThat(count(db, "notification_preferences", survivor)).isZero();
                assertThat(db.queryForList("SELECT label FROM environment_publications WHERE org_id = ?", String.class, survivor))
                        .containsExactly("Surviving catalogue");
                assertThat(connectionBinding(db, survivor)).isEqualTo(archivedBinding);
                assertThat(db.queryForObject("SELECT reason FROM access_requests WHERE org_id = ?", String.class, survivor)).isEqualTo("recent");
                assertThat(connections.forMember(survivor, owner.identity())).isEqualTo(UNAVAILABLE);
                var refreshed = connections.stage(handoff(browser, owner, survivor, "rotate"));
                assertThat(connections.resume(refreshed)).isEqualTo(ACTIVE);
                assertThat(connectionBinding(db, survivor).attempt()).isEqualTo(refreshed.id())
                        .isNotEqualTo(archivedBinding.attempt());
                assertThat(connections.forMember(survivor, owner.identity())).isEqualTo(ACTIVE);
                assertThat(connections.forMember(survivor, otherOwner.identity())).isEqualTo(FORBIDDEN);
                assertThat(count(db, "available_organisation_connections", unknown)).isZero();
                assertThat(count(db, "access_requests", unknown)).isEqualTo(2);
            }

            // The original, trusted deployment completes the first setup that the archive predates.
            try (var app = start(pg, keys)) {
                assertThat(app.getBean(OrganisationConnections.class).resume(pending)).isEqualTo(ACTIVE);
            }
            db.update("UPDATE organisation_connections SET restore_check_at = now() WHERE org_id = ?", unknown);
            try (var app = startRecovery(pg, keys)) {
                await().atMost(Duration.ofSeconds(45)).until(() -> count(db, "available_organisation_connections", unknown) == 1);
                var connections = app.getBean(OrganisationConnections.class);
                assertThat(connections.resume(pending)).isEqualTo(ACTIVE);
                assertThat(connections.forMember(unknown, owner.identity())).isEqualTo(ACTIVE);
                assertThat(count(db, "access_requests", unknown)).isOne();
            }
            Path wrongKeys = keyring(Files.createDirectory(directory.resolve("other")));
            try (var app = startRecovery(pg, wrongKeys)) {
                assertThat(app.getBean(OrganisationConnections.class).forMember(survivor, owner.identity())).isEqualTo(UNAVAILABLE);
            }
        }
    }

    private static ConfigurableApplicationContext startRecovery(PostgreSQLContainer pg, Path keys) throws Exception {
        return start(pg, keys, "recovered", Boolean.getBoolean("sotto.protocol.cloud-restore"));
    }

    private static boolean awaitingRetry(JdbcTemplate db, String org) {
        return db.queryForObject("SELECT restore_check_at > now() FROM organisation_connections WHERE org_id = ?", Boolean.class, org);
    }

    private static JdbcTemplate database(PostgreSQLContainer pg, String name) {
        return new JdbcTemplate(new DriverManagerDataSource("jdbc:postgresql://" + pg.getHost() + ":" +
                pg.getMappedPort(5432) + "/" + name + "?currentSchema=access", "sotto_access", "fixture"));
    }

    private static String run(PostgreSQLContainer pg, String... command) throws Exception {
        var result = pg.execInContainer(command);
        assertThat(result.getExitCode()).as("%s: %s", command[0], result.getStderr()).isZero();
        return result.getStdout();
    }

    private static int count(JdbcTemplate db, String table, String org) {
        return db.queryForObject("SELECT count(*) FROM " + table + " WHERE org_id = ?", Integer.class, org);
    }

    private record ConnectionBinding(UUID attempt, UUID connection, String keyId, String credentialDigest) {}

    private static ConnectionBinding connectionBinding(JdbcTemplate db, String org) {
        return db.queryForObject("""
                SELECT active_attempt, connection_id, key_id, encode(sha256(credential), 'hex') AS credential_digest
                FROM organisation_connections
                WHERE issuer = ? AND org_id = ? AND active_attempt IS NOT NULL
                """, (row, index) -> new ConnectionBinding(
                row.getObject("active_attempt", UUID.class), row.getObject("connection_id", UUID.class),
                row.getString("key_id"), row.getString("credential_digest")), FIXTURE.issuer().toString(), org);
    }

    private static void seed(JdbcTemplate db, String org, int expired, String label) {
        String issuer = FIXTURE.issuer().toString();
        db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, 'env', ?)", issuer, org, label);
        db.update("""
                WITH seeded AS (
                    INSERT INTO access_requests (id, issuer, org_id, env_id, requester_id, label, reason, state)
                    SELECT gen_random_uuid(), ?, ?, 'env', 'member', ?, CASE WHEN n = 0 THEN 'recent' ELSE 'expired' END, 'Declined'
                    FROM generate_series(0, ?) n RETURNING id, reason
                )
                INSERT INTO request_history (request_id, state, actor_id, recorded_at)
                SELECT id, 'Declined', 'owner', CASE WHEN reason = 'expired' THEN now() - interval '91 days' ELSE now() - interval '89 days' END FROM seeded
                """, issuer, org, label, expired);
    }
}
