package uk.co.getsotto.protocolgate;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

final class TwoActiveCloudOrganisations {
    private static final String LABEL = "Payments";

    record Tenant(Owner owner, Owner requester, String org, String environment, String reason, String grant) {
        URI entry() {
            return SOTTO.resolve(API + org + "/entry");
        }

        URI path(String suffix) {
            return SETUP.resolve("/orgs/" + org + suffix);
        }
    }

    record Workflow(Tenant tenant, URI detail) {}

    private final CloudIssuerFixture issuer;
    private final HttpClient api;
    private final Owner reviewer;
    private final List<Tenant> tenants;

    TwoActiveCloudOrganisations(CloudIssuerFixture issuer, HttpClient api, boolean reverse) throws Exception {
        this.issuer = issuer;
        this.api = api;
        reviewer = login(api, "two-active-reviewer-" + reverse);
        issuer.seedPaid(reviewer.identity().userId());

        var actors = new ArrayList<Tenant>();
        for (String name : reverse ? List.of("second", "first") : List.of("first", "second")) {
            Owner owner = login(api, "two-active-owner-" + name + "-" + reverse);
            Owner requester = login(api, "two-active-requester-" + name + "-" + reverse);
            issuer.seedPaid(owner.identity().userId());
            issuer.seedPaid(requester.identity().userId());
            String org = createOrg(api, owner);
            URI members = SOTTO.resolve("/orgs/" + org + "/members");
            addMember(api, owner, members, requester);
            call(api, members, "POST", owner.cookie(),
                    "{\"role\":\"admin\",\"user_id\":\"" + reviewer.identity().userId() + "\"}", 201);
            actors.add(new Tenant(owner, requester, org, createEnvironment(api, owner, org),
                    "Private reason for the " + name + " organisation", name.equals("first") ? "AQID" : "BAUG"));
        }
        tenants = List.copyOf(actors);
        admitBoth();
    }

    List<Workflow> prepare(JdbcTemplate db) throws Exception {
        for (Tenant tenant : tenants) {
            awaitEntry(tenant, 404);
            connect(tenant);
            publish(db, tenant);
        }

        var requests = new ArrayList<Workflow>();
        for (Tenant tenant : tenants) {
            requests.add(requestAccess(tenant));
        }

        Workflow first = requests.getFirst();
        Workflow second = requests.getLast();
        try (var web = browser()) {
            Tenant tenant = first.tenant();
            var connection = signInAt(web, reviewer, tenant.path("/connection"));
            assertThat(connection.body()).contains(tenant.path("/environments").getPath());
            assertCatalogue(web, first.tenant(), second.tenant());
            assertCatalogue(web, second.tenant(), first.tenant());
            approve(web, first, second);
            approve(web, second, first);
            assertQueue(web, first.tenant().path("/reviews/awaiting-grant"), first, second);
            assertQueue(web, second.tenant().path("/reviews/awaiting-grant"), second, first);
            grant(first.tenant());
            assertFulfilled(web, first, second);
        }
        assertIsolated(first, second);
        assertIsolated(second, first);
        return List.copyOf(requests);
    }

    private static void publish(JdbcTemplate db, Tenant tenant) {
        // Model the existing pilot catalogue only after the owner's handoff is confirmed.
        db.update("INSERT INTO access.environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)",
                FIXTURE.issuer().toString(), tenant.org(), tenant.environment(), LABEL);
    }

    private static Workflow requestAccess(Tenant tenant) throws Exception {
        try (var web = browser()) {
            URI environment = tenant.path("/environments/" + tenant.environment());
            var page = signInAt(web, tenant.requester(), environment);
            assertThat(page.body()).contains(LABEL);
            var submitted = submit(web, URI.create(environment + "/requests"), csrf(page.body()), tenant.reason());
            assertThat(submitted.statusCode()).isEqualTo(303);
            return new Workflow(tenant, SETUP.resolve(location(submitted)));
        }
    }

    void grantAcrossRestart(List<Workflow> requests) throws Exception {
        issuer.configure(requests.getLast().tenant().org());
        awaitEntry(requests.getFirst().tenant(), 404);
        awaitEntry(requests.getLast().tenant(), 200);
        grant(requests.getLast().tenant());
    }

    private void grant(Tenant tenant) throws Exception {
        call(api, SOTTO.resolve("/environments/" + tenant.environment() + "/grants"), "POST", tenant.owner().cookie(),
                "{\"user_id\":\"" + tenant.requester().identity().userId()
                        + "\",\"enc_vault_key\":\"" + tenant.grant() + "\"}", 200);
        assertGrant(tenant);
    }

    void verifyRecovery(List<Workflow> requests, JdbcTemplate db) throws Exception {
        Workflow paused = requests.getFirst();
        Workflow survivor = requests.getLast();
        try (var web = browser()) {
            signInAt(web, reviewer, survivor.detail());
            assertFulfilled(web, survivor, paused);
            var blocked = request(web, paused.detail(), null);
            assertThat(blocked.statusCode()).isEqualTo(503);
            assertThat(blocked.body()).doesNotContain(paused.tenant().reason(), LABEL);
            assertCatalogue(web, survivor.tenant(), paused.tenant());

            Tenant tenant = paused.tenant();
            call(api, SOTTO.resolve(API + tenant.org() + "/connection"), "DELETE", tenant.owner().cookie(), null, 204);
            assertFulfilled(web, survivor, paused);
            Tenant connected = survivor.tenant();
            var extra = new Tenant(connected.owner(), connected.requester(), connected.org(),
                    createEnvironment(api, connected.owner(), connected.org()),
                    "New request while the other organisation is disconnected", connected.grant());
            publish(db, extra);
            Workflow newRequest = requestAccess(extra);
            approve(web, newRequest, paused);
            assertQueue(web, extra.path("/reviews/awaiting-grant"), newRequest, paused);
            grant(extra);
            assertFulfilled(web, newRequest, paused);
            admitBoth();
            awaitEntry(tenant, 404);
            connect(tenant);
            assertFulfilled(web, paused, survivor);
            assertFulfilled(web, survivor, paused);
            assertCatalogue(web, tenant, survivor.tenant());
        }
        for (Workflow workflow : requests) assertGrant(workflow.tenant());
        assertIsolated(paused, survivor);
        assertIsolated(survivor, paused);
    }

    private void admitBoth() throws Exception {
        issuer.configure(tenants.getFirst().org() + "," + tenants.getLast().org());
        for (Tenant tenant : tenants) {
            URI connection = SOTTO.resolve(API + tenant.org() + "/connection");
            await().atMost(Duration.ofSeconds(45)).until(() -> {
                var response = request(api, connection, tenant.owner().cookie());
                return response.statusCode() == 200
                        && ProtocolFixture.JSON.readTree(response.body()).path("pilot_admitted").asBoolean();
            });
        }
    }

    private void connect(Tenant tenant) throws Exception {
        try (var web = browser()) {
            PackagedAccessFixture.connect(web, handoff(api, tenant.owner(), tenant.org(), "enable"));
        }
        var entry = call(api, tenant.entry(), "GET", reviewer.cookie(), null, 200);
        assertThat(ProtocolFixture.JSON.readTree(entry.body()).required("launch_url").asString())
                .isEqualTo(tenant.path("/connection").toString());
    }

    private void awaitEntry(Tenant tenant, int status) {
        await().atMost(Duration.ofSeconds(45)).until(() -> request(api, tenant.entry(), reviewer.cookie()).statusCode() == status);
    }

    private static void assertCatalogue(HttpClient web, Tenant own, Tenant foreign) throws Exception {
        var catalogue = request(web, own.path("/environments"), null);
        assertThat(catalogue.statusCode()).isEqualTo(200);
        assertThat(catalogue.body()).contains(own.path("/environments/" + own.environment()).getPath(), LABEL)
                .doesNotContain(foreign.environment());
    }

    private static void assertQueue(HttpClient web, URI queue, Workflow own, Workflow foreign) throws Exception {
        var page = request(web, queue, null);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).containsOnlyOnce("href=\"/requests/").contains("href=\"" + own.detail().getPath())
                .doesNotContain(foreign.detail().getPath(), "Next page");
    }

    private static void approve(HttpClient web, Workflow own, Workflow foreign) throws Exception {
        assertQueue(web, own.tenant().path("/reviews"), own, foreign);
        var detail = request(web, own.detail(), null);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains(LABEL, own.tenant().reason(), own.tenant().path("/reviews").getPath())
                .doesNotContain(foreign.tenant().reason(), foreign.tenant().path("/reviews").getPath());
        assertThat(action(web, own.detail(), csrf(detail.body()), "approve").statusCode()).isEqualTo(303);
    }

    private void assertIsolated(Workflow own, Workflow foreign) throws Exception {
        try (var web = browser()) {
            var detail = signInAt(web, own.tenant().requester(), own.detail());
            assertThat(detail.body()).contains(own.tenant().reason()).doesNotContain(foreign.tenant().reason());
            for (String path : List.of("/environments", "/reviews", "/reviews/awaiting-grant")) {
                var forbidden = request(web, foreign.tenant().path(path), null);
                assertThat(forbidden.statusCode()).isEqualTo(403);
                assertThat(forbidden.body()).doesNotContain(LABEL, foreign.detail().getPath(), foreign.tenant().reason());
            }
            var missing = request(web, foreign.detail(), null);
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat(missing.body()).doesNotContain(LABEL, foreign.tenant().reason());
        }
    }

    private void assertGrant(Tenant tenant) throws Exception {
        var grant = call(api, SOTTO.resolve("/environments/" + tenant.environment() + "/grant"), "GET", tenant.requester().cookie(), null, 200);
        assertThat(ProtocolFixture.JSON.readTree(grant.body()).required("enc_vault_key").asString()).isEqualTo(tenant.grant());
    }

    private static void assertFulfilled(HttpClient web, Workflow own, Workflow foreign) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            var page = request(web, own.detail(), null);
            assertThat(page.statusCode()).isEqualTo(200);
            assertThat(page.body()).contains(LABEL, own.tenant().reason(), own.tenant().path("/reviews").getPath(),
                            "<dd>Fulfilled</dd>")
                    .containsOnlyOnce("<strong>Approved</strong>")
                    .containsOnlyOnce("<strong>Fulfilled</strong>")
                    .doesNotContain(foreign.tenant().reason(), foreign.tenant().path("/reviews").getPath());
            var queue = request(web, own.tenant().path("/reviews/awaiting-grant"), null);
            assertThat(queue.statusCode()).isEqualTo(200);
            assertThat(queue.body()).contains("No approved requests awaiting a grant on this page.")
                    .doesNotContain(own.detail().getPath(), foreign.detail().getPath());
        });
    }
}
