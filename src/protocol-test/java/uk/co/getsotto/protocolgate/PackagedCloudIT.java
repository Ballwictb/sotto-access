package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;
import static uk.co.getsotto.protocolgate.PackagedAccessFixture.*;

class PackagedCloudIT {
    @Test
    void enforcesCloudEligibilityThroughThePackagedService(@TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        Testcontainers.exposeHostPorts(FIXTURE.issuer().getPort());
        try (var network = Network.newNetwork(); var pg = postgres().withNetwork(network).withNetworkAliases("postgres").withAccessToHost(true);
                var edge = edge(network); var api = FIXTURE.httpClient()) {
            pg.start();
            edge.start();
            Owner owner = login(api, "packaged-cloud-owner");
            Owner member = login(api, "packaged-cloud-member");
            Owner admin = login(api, "packaged-cloud-admin");
            String org = createOrg(api, owner);
            addMember(api, owner, SOTTO.resolve("/orgs/" + org + "/members"), member);
            call(api, SOTTO.resolve("/orgs/" + org + "/members"), "POST", owner.cookie(),
                    "{\"role\":\"admin\",\"user_id\":\"" + admin.identity().userId() + "\"}", 201);
            String environment = createEnvironment(api, owner, org);
            issuer.seedPaid(owner.identity().userId());
            issuer.seedPaid(member.identity().userId());
            issuer.seedPaid(admin.identity().userId());
            issuer.configure(org);
            issuer.awaitCloud(api);

            Path keyring = keyring(temp);
            try (var app = image("sotto.release.image", network, hosts(pg), keyring)
                        .withEnv("ACCESS_CLOUD_POLICY_ENABLED", "true");
                    var ownerWeb = browser(); var memberWeb = browser(); var adminWeb = browser()) {
                app.start();
                waitForAccess(api);
                connect(ownerWeb, handoff(api, owner, org, "enable"));
                var entry = request(api, SOTTO.resolve(API + org + "/entry"), member.cookie());
                assertThat(entry.statusCode()).isEqualTo(200);
                URI connection = URI.create(ProtocolFixture.JSON.readTree(entry.body()).required("launch_url").asString());
                assertThat(connection).isEqualTo(SETUP.resolve("/orgs/" + org + "/connection"));
                signInAt(memberWeb, member, connection);

                URI catalogue = SETUP.resolve("/orgs/" + org + "/environments");
                var empty = signInAt(ownerWeb, owner, catalogue);
                assertThat(empty.body()).contains("No published environments", "Publish environment");
                String ownerToken = csrf(empty.body());
                URI page = URI.create(catalogue + "/" + environment);
                URI editor = URI.create(page + "/edit-label");
                URI unpublish = URI.create(page + "/unpublish");
                var published = publish(ownerWeb, catalogue, ownerToken, environment, "Private staging");
                assertThat(published.statusCode()).isEqualTo(303);
                assertThat(publish(ownerWeb, catalogue, ownerToken, environment, "Private staging").statusCode()).isEqualTo(303);
                assertThat(request(ownerWeb, catalogue, null).body())
                        .containsOnlyOnce("Private staging (" + environment + ")</a>")
                        .contains(editor.getPath(), unpublish.getPath());
                assertThat(request(memberWeb, editor, null).statusCode()).isEqualTo(403);
                assertThat(request(memberWeb, unpublish, null).statusCode()).isEqualTo(403);
                String token = csrf(request(memberWeb, page, null).body());
                var submitted = submit(memberWeb, URI.create(page + "/requests"), token, "private handover");
                assertThat(submitted.statusCode()).isEqualTo(303);
                URI detail = SETUP.resolve(location(submitted));
                assertThat(request(memberWeb, detail, null).body()).contains("private handover", "<dd>Pending</dd>");

                var edit = request(ownerWeb, editor, null);
                assertThat(edit.statusCode()).isEqualTo(200);
                var renamed = postForm(ownerWeb, editor,
                        "version=" + version(edit.body()) + "&label=" + encode("Development") + "&_csrf=" + encode(csrf(edit.body())));
                assertThat(renamed.statusCode()).isEqualTo(303);
                assertThat(request(memberWeb, page, null).body()).contains("<h1>Development</h1>");
                assertThat(request(memberWeb, detail, null).body()).contains("<h1>Private staging</h1>");

                assertThat(action(ownerWeb, detail, ownerToken, "approve").statusCode()).isEqualTo(303);
                String adminToken = csrf(signInAt(adminWeb, admin, page).body());
                URI pending = requestAccess(adminWeb, page, adminToken);
                URI dashboard = SETUP.resolve("/orgs/" + org + "/dashboard");
                try (var fresh = browser()) {
                    var mine = signInAt(fresh, member, dashboard);
                    assertThat(mine.body()).contains("Open My requests (0 pending, 1 awaiting grant)")
                            .doesNotContain("Review queue", "Recent request activity", "Private staging");
                }
                var overview = request(adminWeb, dashboard, null);
                assertThat(overview.body()).contains("Open My requests (1 pending, 0 awaiting grant)",
                        "Review queue (0 pending)", "Awaiting grant (1)", "Recent request activity", detail.getPath())
                        .doesNotContain("private handover");

                var preview = request(adminWeb, unpublish, null);
                assertThat(preview.statusCode()).isEqualTo(200);
                assertThat(preview.body()).contains("Unpublish Development?", "<dt>Pending requests</dt><dd>1</dd>",
                        "<dt>Approved requests</dt><dd>1</dd>", "Cancel");
                String confirm = "version=" + version(preview.body()) + "&_csrf=" + encode(csrf(preview.body()));

                // Following Cancel is a read. Both requests and the publication remain intact.
                assertThat(request(adminWeb, catalogue, null).body()).contains(page.getPath());
                assertThat(request(adminWeb, pending, null).body()).contains("<dd>Pending</dd>");
                assertThat(request(memberWeb, detail, null).body()).contains("<dd>Approved</dd>");
                issuer.setCoverageEnd(admin.identity().userId(), 1);
                assertThat(request(adminWeb, dashboard, null).body()).contains("Reviews paused", "Open My requests")
                        .doesNotContain("Review queue", "Recent request activity");
                assertThat(postForm(adminWeb, unpublish, confirm).statusCode()).isEqualTo(403);
                assertThat(request(ownerWeb, catalogue, null).body()).contains(page.getPath());
                assertThat(request(memberWeb, detail, null).body()).contains("<dd>Approved</dd>");

                URI grant = SOTTO.resolve("/environments/" + environment + "/grant");
                String originalGrant = call(api, grant, "GET", owner.cookie(), null, 200).body();
                issuer.setCoverageEnd(admin.identity().userId(), -1);
                assertThat(postForm(adminWeb, unpublish, confirm).statusCode()).isEqualTo(303);
                assertThat(submit(memberWeb, URI.create(page + "/requests"), token, "late").statusCode()).isEqualTo(404);
                assertThat(request(memberWeb, detail, null).body())
                        .contains("<dd>Closed</dd>", "<strong>Approved</strong>").containsOnlyOnce("<strong>Closed</strong>");
                assertThat(request(adminWeb, pending, null).body()).contains("<dd>Closed</dd>");
                assertThat(call(api, grant, "GET", owner.cookie(), null, 200).body()).isEqualTo(originalGrant);
                assertThat(publish(ownerWeb, catalogue, ownerToken, environment, "Development again").statusCode()).isEqualTo(303);
                assertThat(postForm(adminWeb, unpublish, confirm).statusCode()).isEqualTo(404);
                assertThat(request(memberWeb, page, null).body()).contains("Development again", "Request access for myself");
                assertThat(request(memberWeb, detail, null).body()).contains("<h1>Private staging</h1>", "<dd>Closed</dd>");

                issuer.setCoverageEnd(member.identity().userId(), 1);
                var export = request(memberWeb, detail, null);
                assertThat(export.statusCode()).isEqualTo(200);
                assertThat(export.body()).contains("private handover", "<dd>Closed</dd>");
                assertThat(submit(memberWeb, URI.create(page + "/requests"), token, "blocked").statusCode()).isEqualTo(403);

                issuer.setCoverageEnd(member.identity().userId(), 31);
                var expired = request(memberWeb, detail, null);
                assertThat(expired.statusCode()).isEqualTo(403);
                assertThat(expired.body()).doesNotContain("private handover", "Private staging");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void qualifiesTwoActiveOrganisationsThroughThePackagedService(boolean reverse, @TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        Testcontainers.exposeHostPorts(FIXTURE.issuer().getPort());
        try (var network = Network.newNetwork(); var pg = postgres().withNetwork(network).withNetworkAliases("postgres").withAccessToHost(true);
                var edge = edge(network); var api = FIXTURE.httpClient()) {
            pg.start();
            edge.start();
            var scenario = new TwoActiveCloudOrganisations(issuer, api, reverse);
            Path keys = keyring(temp);
            String hosts = hosts(pg);
            List<TwoActiveCloudOrganisations.Workflow> requests;
            try (var app = image("sotto.release.image", network, hosts, keys)
                    .withEnv("ACCESS_CLOUD_POLICY_ENABLED", "true")) {
                app.start();
                waitForAccess(api);
                requests = scenario.prepare(database(pg));
            }
            scenario.grantAcrossRestart(requests);
            try (var app = image("sotto.release.image", network, hosts, keys)
                    .withEnv("ACCESS_CLOUD_POLICY_ENABLED", "true")) {
                app.start();
                waitForAccess(api);
                scenario.verifyRecovery(requests, database(pg));
            }
        }
    }

    private static String version(String html) {
        var field = java.util.regex.Pattern.compile("name=\"version\" value=\"([0-9]+)\"").matcher(html);
        assertThat(field.find()).isTrue();
        return field.group(1);
    }

    private static JdbcTemplate database(PostgreSQLContainer pg) {
        return new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/sotto_access",
                "sotto_access", "fixture"));
    }
}
