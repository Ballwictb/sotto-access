package uk.co.getsotto.protocolgate;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import uk.co.getsotto.access.sotto.ConnectionApi;
import uk.co.getsotto.access.sotto.SottoClient;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static uk.co.getsotto.protocolgate.BrowserExchange.*;
import static uk.co.getsotto.protocolgate.ConnectedFixture.*;

class CloudEligibilityIT {
    @Test
    void qualifiesTheOptInWorkflowAcrossCoverageChangesAndOutages(@TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        var upstream = issuer.database();

        try (var pg = postgres(); var api = FIXTURE.httpClient()) {
            pg.start();
            Owner owner = login(api, "cloud-owner");
            Owner reviewer = login(api, "cloud-reviewer");
            Owner member = login(api, "cloud-member");
            Owner outsider = login(api, "cloud-outsider");
            String org = createOrg(api, owner);
            String otherOrg = createOrg(api, owner);
            for (String candidate : List.of(org, otherOrg)) {
                URI members = SOTTO.resolve("/orgs/" + candidate + "/members");
                addMember(api, owner, members, member);
                call(api, members, "POST", owner.cookie(),
                        "{\"role\":\"admin\",\"user_id\":\"" + reviewer.identity().userId() + "\"}", 201);
            }
            addMember(api, owner, SOTTO.resolve("/orgs/" + otherOrg + "/members"), outsider);
            String first = createEnvironment(api, owner, org);
            String second = createEnvironment(api, owner, org);
            String grantEnvironment = createEnvironment(api, owner, org);
            URI catalogue = SETUP.resolve("/orgs/" + org + "/environments");
            URI environment = URI.create(catalogue + "/" + first);
            URI pendingEnvironment = URI.create(catalogue + "/" + second);
            URI grantPage = URI.create(catalogue + "/" + grantEnvironment);
            URI queue = SETUP.resolve("/orgs/" + org + "/reviews");
            URI awaitingGrant = URI.create(queue + "/awaiting-grant");
            URI nextReview = URI.create(queue + "/next");

            var keys = keyring(temp);
            for (Owner person : List.of(owner, reviewer, member, outsider)) {
                issuer.seedPaid(person.identity().userId());
            }
            issuer.configure(org + "," + otherOrg);
            issuer.awaitCloud(api);

            URI entry = SOTTO.resolve(API + org + "/entry");
            URI otherEntry = SOTTO.resolve(API + otherOrg + "/entry");
            URI grantRequest;
            URI pending;
            try (var app = startCloud(pg, keys); var ownerWeb = browser(); var memberWeb = browser();
                    var reviewerWeb = browser(); var outsiderWeb = browser()) {
                assertThat(request(api, entry, member.cookie()).statusCode()).isEqualTo(404);
                call(api, SOTTO.resolve(API + org + "/connection/enable"), "POST", reviewer.cookie(), null, 403);
                enableInBrowser(api, ownerWeb, owner, org);
                assertLaunch(api, member, org, entry);
                assertThat(request(api, otherEntry, member.cookie()).statusCode()).isEqualTo(404);
                var otherStatus = call(api, SOTTO.resolve(API + otherOrg + "/connection"), "GET", owner.cookie(), null, 200);
                var other = ProtocolFixture.JSON.readTree(otherStatus.body());
                assertThat(other.required("pilot_admitted").asBoolean()).isTrue();
                assertThat(other.required("connection").asString()).isEqualTo("disconnected");

                // Seed the catalogue for this request eligibility scenario.
                var db = app.getBean(JdbcTemplate.class);
                for (String[] publication : List.of(new String[]{first, "Payments"}, new String[]{second, "Reporting"},
                        new String[]{grantEnvironment, "Releases"})) {
                    db.update("INSERT INTO environment_publications (issuer, org_id, env_id, label) VALUES (?, ?, ?, ?)",
                            FIXTURE.issuer().toString(), org, publication[0], publication[1]);
                }
                var bookmarked = signInAt(memberWeb, member, URI.create(catalogue + "?page=2"));
                assertThat(bookmarked.body()).contains("Previous page").doesNotContain("Payments");
                assertThat(request(memberWeb, catalogue, null).body()).contains("Payments");
                URI inbox = SETUP.resolve("/orgs/" + org + "/notifications");
                var reviewerInbox = signInAt(reviewerWeb, reviewer, inbox);
                assertThat(reviewerInbox.body()).contains("Turn on notifications");
                assertThat(postForm(reviewerWeb, inbox, "enabled=true&_csrf=" + encode(csrf(reviewerInbox.body())))
                        .statusCode()).isEqualTo(303);
                var memberInbox = request(memberWeb, inbox, null);
                assertThat(postForm(memberWeb, inbox, "enabled=true&_csrf=" + encode(csrf(memberInbox.body())))
                        .statusCode()).isEqualTo(303);
                String memberToken = csrf(request(memberWeb, environment, null).body());
                var submitted = submit(memberWeb, URI.create(environment + "/requests"), memberToken, "private handover");
                assertThat(submitted.statusCode()).isEqualTo(303);
                URI approved = SETUP.resolve(location(submitted));
                pending = requestAccess(memberWeb, pendingEnvironment, memberToken);
                assertThat(request(memberWeb, approved, null).body()).contains("Copy request link");
                URI myRequests = SETUP.resolve("/orgs/" + org + "/my-requests");
                try (var fresh = browser()) {
                    var mine = signInAt(fresh, member, myRequests);
                    assertThat(mine.body()).contains("My requests", approved.getPath(), pending.getPath())
                            .doesNotContain("private handover");
                    assertThat(request(fresh, approved, null).body()).contains("private handover");
                }
                assertThat(request(memberWeb, SETUP.resolve("/js/request-history-time.js"), null).statusCode()).isEqualTo(200);
                var newNotices = request(reviewerWeb, inbox, null);
                assertThat(newNotices.body()).contains("New request to review", approved.getPath())
                        .doesNotContain("private handover", "Payments");
                assertThat(request(memberWeb, inbox, null).body()).doesNotContain(approved.getPath());
                String reviewerToken = csrf(request(reviewerWeb, approved, null).body());
                assertThat(action(reviewerWeb, approved, reviewerToken, "approve").statusCode()).isEqualTo(303);
                var decisions = request(memberWeb, inbox, null);
                assertThat(decisions.body()).contains("Your request was approved", approved.getPath())
                        .doesNotContain("private handover", "Payments");
                assertThat(request(reviewerWeb, inbox, null).body()).doesNotContain(approved.getPath());
                await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
                    var digest = request(reviewerWeb, inbox, null);
                    assertThat(digest.body()).containsOnlyOnce("Grants awaiting follow-up")
                            .contains("One overdue approval is awaiting a grant.", awaitingGrant.getPath())
                            .doesNotContain("private handover");
                    assertThat(request(memberWeb, inbox, null).body()).doesNotContain("Grants awaiting follow-up");
                });
                assertThat(request(reviewerWeb, approved, null).body()).contains(
                        "Awaiting grant in Sotto", "href=\"" + nextReview.getPath() + "\">Review next pending request</a>");
                try (var grantWeb = browser(); var fresh = browser()) {
                    var handover = signInAt(grantWeb, owner, awaitingGrant);
                    var fromQueue = URI.create(approved + "?awaitingGrantPage=1");
                    assertThat(handover.body()).contains("Payments", "href=\"" + fromQueue.getRawPath() + "?awaitingGrantPage=1\"")
                            .doesNotContain("Reporting", "private handover");
                    assertThat(signInAt(fresh, owner, fromQueue).body()).contains("Open environment in Sotto",
                            "href=\"" + awaitingGrant.getPath() + "\">Back to awaiting grant</a>",
                            "id=\"direct-request-link\" href=\"" + approved.getPath() + "\"");
                }
                var memberQueue = request(memberWeb, awaitingGrant, null);
                assertThat(memberQueue.statusCode()).isEqualTo(403);
                assertThat(memberQueue.body()).doesNotContain("Payments", "private handover");
                try (var continuing = browser()) {
                    var redirect = signInAt(continuing, reviewer, nextReview, 302);
                    assertThat(nextReview.resolve(location(redirect))).isEqualTo(pending);
                    assertThat(request(continuing, pending, null).body())
                            .contains("<h1>Reporting</h1>", "<dd>Pending</dd>", "Approve request");
                }

                var otherCatalogue = request(memberWeb, SETUP.resolve("/orgs/" + otherOrg + "/environments"), null);
                assertThat(otherCatalogue.statusCode()).isEqualTo(403);
                assertThat(otherCatalogue.body()).doesNotContain("Payments", "Reporting", "Releases");
                var foreign = signInAt(outsiderWeb, outsider, approved, 404);
                assertThat(foreign.body()).doesNotContain("private handover", "Payments");
                grantRequest = requestAccess(memberWeb, grantPage, memberToken);
                assertThat(action(reviewerWeb, grantRequest, reviewerToken, "approve").statusCode()).isEqualTo(303);
                assertThat(request(memberWeb, grantRequest, null).body()).contains("<dd>Approved</dd>");

                issuer.configure("@offline");
                await().atMost(Duration.ofSeconds(30)).until(() -> request(api, SOTTO.resolve("/server/info"), null)
                        .statusCode() == 502);
                var unreachable = request(memberWeb, approved, null);
                assertThat(unreachable.statusCode()).isEqualTo(503);
                assertThat(unreachable.body()).doesNotContain("private handover", "Payments");
                issuer.configure(org + "," + otherOrg);
                await().atMost(Duration.ofSeconds(45)).until(() -> request(api, entry, member.cookie()).statusCode() == 200);
                assertThat(request(memberWeb, approved, null).body()).contains("private handover");

                for (Owner person : List.of(reviewer, member)) issuer.setCoverageEnd(person.identity().userId(), 1);
                var exportView = request(memberWeb, approved, null);
                assertThat(exportView.statusCode()).isEqualTo(200);
                assertThat(exportView.body()).contains("private handover", "Withdraw request");
                assertThat(request(memberWeb, pendingEnvironment, null).body()).doesNotContain("Request access for myself");
                assertThat(submit(memberWeb, URI.create(environment + "/requests"), memberToken, "blocked").statusCode()).isEqualTo(403);
                var queueView = request(reviewerWeb, queue, null);
                assertThat(queueView.statusCode()).isEqualTo(200);
                assertThat(queueView.body()).contains("Reporting", "Review actions are unavailable", "Show local time");
                var grantView = request(reviewerWeb, awaitingGrant, null);
                assertThat(grantView.statusCode()).isEqualTo(200);
                assertThat(grantView.body()).contains("Payments", "Releases", "Review actions are unavailable", "Show local time")
                        .doesNotContain("Reporting");
                var pausedReview = request(reviewerWeb, nextReview, null);
                assertThat(pausedReview.statusCode()).isEqualTo(302);
                assertThat(nextReview.resolve(location(pausedReview))).isEqualTo(queue);
                assertThat(request(reviewerWeb, approved, null).body()).doesNotContain("Review next pending request");
                assertThat(request(reviewerWeb, pending, null).body()).doesNotContain("Approve request", "Decline request");
                assertThat(action(reviewerWeb, pending, reviewerToken, "approve").statusCode()).isEqualTo(403);
                assertThat(action(reviewerWeb, approved, reviewerToken, "withdraw").statusCode()).isEqualTo(403);
                assertThat(action(memberWeb, approved, memberToken, "withdraw").statusCode()).isEqualTo(303);
                assertThat(request(memberWeb, approved, null).body()).contains("<strong>Approved</strong>", "<strong>Withdrawn</strong>");
                try (var fresh = browser()) {
                    var completed = signInAt(fresh, member, URI.create(myRequests + "/completed?page=1"));
                    assertThat(completed.body()).contains("My requests", "Withdrawn", approved.getPath())
                            .doesNotContain(pending.getPath(), "private handover");
                }

                issuer.setCoverageEnd(member.identity().userId(), 31);
                var expired = request(memberWeb, approved, null);
                assertThat(expired.statusCode()).isEqualTo(403);
                assertThat(expired.body()).doesNotContain("private handover", "Payments", "Withdrawn");
                var optOut = request(memberWeb, inbox, null);
                assertThat(optOut.statusCode()).isEqualTo(403);
                assertThat(optOut.body()).contains("Turn off notifications").doesNotContain(approved.getPath());
                var disabled = postForm(memberWeb, inbox, "enabled=false&_csrf=" + encode(csrf(optOut.body())));
                assertThat(disabled.statusCode()).isEqualTo(200);
                assertThat(disabled.body()).contains("In-app notifications are off");

                assertThat(action(memberWeb, pending, memberToken, "withdraw").statusCode()).isEqualTo(403);

                String reviewerId = reviewer.identity().userId();
                upstream.update("DELETE FROM cloud_coverage_revision_facts WHERE beneficiary_id = ?", reviewerId);
                upstream.update("""
                        UPDATE cloud_coverage_revisions SET status = 'unavailable', fact_count = 0,
                            unavailable_reason = 'needs_reconciliation' WHERE beneficiary_id = ?
                        """, reviewerId);
                var unavailable = request(reviewerWeb, approved, null);
                assertThat(unavailable.statusCode()).isEqualTo(503);
                assertThat(unavailable.body()).doesNotContain("private handover", "Payments");
                assertThat(request(reviewerWeb, queue, null).statusCode()).isEqualTo(503);
                assertThat(action(reviewerWeb, pending, reviewerToken, "approve").statusCode()).isEqualTo(503);

                issuer.configure("");
                var lifecycle = app.getBean(ConnectionApi.class);
                await().ignoreExceptions().atMost(Duration.ofSeconds(45)).until(() -> {
                    if (request(api, entry, member.cookie()).statusCode() != 404) return false;
                    var paused = request(memberWeb, approved, null);
                    return paused.statusCode() == 503 && lifecycle.lifecycle(org) == ConnectionApi.Lifecycle.CONNECTED
                            && !paused.body().contains("private handover") && !paused.body().contains("Payments");
                });
                issuer.configure(org + "," + otherOrg);
                await().atMost(Duration.ofSeconds(45)).until(() -> request(api, entry, member.cookie()).statusCode() == 200);
            }

            assertThatThrownBy(() -> request(api, SETUP, null)).isInstanceOf(ConnectException.class);
            issuer.setCoverageEnd(member.identity().userId(), -1);
            for (String target : List.of(grantEnvironment, second)) {
                call(api, SOTTO.resolve("/environments/" + target + "/grants"), "POST", owner.cookie(),
                        "{\"user_id\":\"" + member.identity().userId() + "\",\"enc_vault_key\":\"AQID\"}", 200);
                var grant = call(api, SOTTO.resolve("/environments/" + target + "/grant"), "GET", member.cookie(), null, 200);
                assertThat(ProtocolFixture.JSON.readTree(grant.body()).required("enc_vault_key").asString()).isEqualTo("AQID");
            }

            ConnectionApi.Stage active;
            try (var app = startCloud(pg, keys); var ownerWeb = browser()) {
                var history = signInAt(ownerWeb, owner, grantRequest);
                assertThat(history.body()).contains("<strong>Approved</strong>");
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                    var refreshed = request(ownerWeb, grantRequest, null);
                    assertThat(refreshed.statusCode()).isEqualTo(200);
                    assertThat(refreshed.body()).contains("<dd>Fulfilled</dd>", "<strong>Approved</strong>");
                    var shortcut = request(ownerWeb, pending, null);
                    assertThat(shortcut.statusCode()).isEqualTo(200);
                    assertThat(shortcut.body()).contains("<dd>Access already granted</dd>").doesNotContain("<strong>Approved</strong>");
                });
                assertThat(request(ownerWeb, awaitingGrant, null).body()).contains("No approved requests awaiting a grant on this page.");

                var connections = app.getBean(ConnectionApi.class);
                // Keep a fixture-only copy of an issued credential to check its scope and revocation.
                active = connections.redeem(handoff(api, owner, org, "rotate"));
                connections.verify(active.attempt(), active.token());
                connections.confirm(active.attempt(), active.token());
                assertThat(connections.membership(org, active.token(), member.identity().userId())).isPresent();
                assertUnauthenticated(() -> connections.membership(otherOrg, active.token(), member.identity().userId()));
            }

            issuer.setCoverageEnd(owner.identity().userId(), 31);
            URI disconnect = SOTTO.resolve(API + org + "/connection");
            call(api, disconnect, "DELETE", reviewer.cookie(), null, 403);
            assertLaunch(api, member, org, entry);
            assertThatThrownBy(() -> request(api, SETUP, null)).isInstanceOf(ConnectException.class);
            call(api, disconnect, "DELETE", owner.cookie(), null, 204);
            assertThat(request(api, entry, member.cookie()).statusCode()).isEqualTo(404);
            try (var app = startCloud(pg, keys)) {
                var connections = app.getBean(ConnectionApi.class);
                assertThat(connections.lifecycle(org)).isEqualTo(ConnectionApi.Lifecycle.DISCONNECTED);
                assertUnauthenticated(() -> connections.membership(org, active.token(), member.identity().userId()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void qualifiesTwoActiveOrganisations(boolean reverse, @TempDir Path temp) throws Exception {
        var issuer = CloudIssuerFixture.load();
        Path keys = keyring(temp);
        try (var pg = postgres(); var api = FIXTURE.httpClient()) {
            pg.start();
            var scenario = new TwoActiveCloudOrganisations(issuer, api, reverse);
            List<TwoActiveCloudOrganisations.Workflow> requests;
            try (var app = startCloud(pg, keys)) {
                requests = scenario.prepare(app.getBean(JdbcTemplate.class));
            }
            assertThatThrownBy(() -> request(api, SETUP, null)).isInstanceOf(ConnectException.class);
            scenario.grantAcrossRestart(requests);
            try (var app = startCloud(pg, keys)) {
                scenario.verifyRecovery(requests, app.getBean(JdbcTemplate.class));
            }
        }
    }

    private static ConfigurableApplicationContext startCloud(PostgreSQLContainer pg, Path keys)
            throws Exception {
        return start(pg, keys, "sotto_access", true, "access.reconciliation.interval=10s", "access.grant-reminders.initial-wait=0s");
    }

    private static void enableInBrowser(HttpClient api, HttpClient browser, Owner owner, String org) throws Exception {
        String code = handoff(api, owner, org, "enable");
        String token = csrf(request(browser, SETUP, null).body());
        var completed = postForm(browser, SETUP, "code=" + encode(code) + "&_csrf=" + encode(token));
        assertThat(completed.statusCode()).isEqualTo(303);
        var receipt = request(browser, SETUP.resolve(location(completed)), null);
        assertThat(receipt.statusCode()).isEqualTo(200);
        assertThat(receipt.body()).contains("Sotto confirmed this setup.").doesNotContain(code);
    }

    private static void assertLaunch(HttpClient api, Owner member, String org, URI entry) throws Exception {
        var launched = request(api, entry, member.cookie());
        assertThat(launched.statusCode()).isEqualTo(200);
        assertThat(ProtocolFixture.JSON.readTree(launched.body()).required("launch_url").asString())
                .isEqualTo(SETUP.resolve("/orgs/" + org + "/connection").toString());
    }

    private static void assertUnauthenticated(ThrowingCallable lookup) {
        assertThatThrownBy(lookup).isInstanceOfSatisfying(SottoClient.Failure.class,
                failure -> assertThat(failure.kind()).isEqualTo(SottoClient.Kind.UNAUTHENTICATED));
    }

}
