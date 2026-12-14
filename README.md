# Sotto Access

An open-source companion service for requesting and reviewing access to [Sotto](https://github.com/getsotto/sotto) environments. Sotto Access records requests and their history. Sotto owns identity, organisation membership, and environment grants.

For a self hosted installation, run the packaged service behind the Sotto HTTPS edge with a dedicated PostgreSQL database. The installation guide lists the candidate versions and release verification requirements. [Install and upgrade Sotto Access](docs/self-hosting.md)

## Run locally

Use JDK 25 and Docker with Compose. The Maven Wrapper downloads and verifies Maven 3.9.16 on first use. On macOS and Linux, install `unzip` so the wrapper can extract the pinned ZIP archive.

```sh
./mvnw verify
docker compose up --wait postgres
export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:55432/sotto_access
export SPRING_DATASOURCE_USERNAME=sotto_access
export SPRING_DATASOURCE_PASSWORD=local-access
./mvnw spring-boot:run
```

The local database listens on `127.0.0.1:55432` by default. If that port is in
use, replace the database startup and datasource URL lines above with these.

```sh
export ACCESS_DB_HOST_PORT=55433
docker compose up --wait postgres
export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:55433/sotto_access
```

On Windows, use `.\mvnw.cmd` in place of `./mvnw` and PowerShell's `$env:NAME = 'value'` syntax for the variables. Open [the local application](http://localhost:8080/) or check its health from another terminal.

```sh
curl --fail http://localhost:8080/actuator/health
```

The Compose service uses development credentials and keeps its database in a named volume. Use `docker compose stop postgres` to stop it and retain the data.

The build produces an executable Spring Boot JAR. Run it with `java -jar target/sotto-access-0.2.0.jar` and the same datasource variables.

See [the contribution guide](CONTRIBUTING.md) for test conventions and [database setup](docs/database.md) for a separate Access role and database on an existing PostgreSQL server.

## Sotto protocol gate

The opt-in protocol gate runs Spring Security and two Java signing implementations through the pinned Sotto server and Caddy. It uses disposable PostgreSQL, mock sign-in and temporary keys. [Run the protocol gate](docs/protocol-gate.md)

## Connect a self-hosted Sotto issuer

Give Access its own HTTPS host. In Sotto, register that host's exact
`/login/oauth2/code/sotto` callback, the client ID and the public half of a
P-256 deployment key. Mount the PKCS#8 private PEM and matching public PEM
read-only in Access. Sotto keeps its separate issuer signing key.
[Configure the Sotto issuer](https://github.com/getsotto/sotto/blob/50a45a74c138933aaa862f5265ac21b8b4e1efeb/deploy/ACCESS-ISSUER.md)

```sh
export ACCESS_SOTTO_ENABLED=true
export ACCESS_SOTTO_ISSUER=https://sotto.example.org/integrations/access/oidc
export ACCESS_SOTTO_CALLBACK=https://access.example.org/login/oauth2/code/sotto
export ACCESS_SOTTO_CLIENTID=sotto-access
export ACCESS_SOTTO_PRIVATEKEY=/run/keys/deployment.pem
export ACCESS_SOTTO_PUBLICKEY=/run/keys/deployment.pub.pem
```

Terminate TLS at a trusted proxy that preserves the external host and scheme.
When the proxy connects to Spring over HTTP, configure Spring's forwarded header
support (for example `SERVER_FORWARDHEADERSSTRATEGY=framework`), overwrite
incoming forwarding headers at the proxy and restrict backend access to that
proxy. The callback must match the configured public URL. The loopback gate
uses an HTTPS callback on 127.0.0.1 with a separate Sotto cookie host.

Choose **Sign in with Sotto** on the Access home page. Access starts an OIDC
code exchange with S256 PKCE and authenticates to the pinned issuer with an
ES256 client assertion. Its host-only session cookie identifies the validated
issuer and user ID. Use the sign out form to end the Access session.

Opening a request link while signed out starts sign-in for its local path. To start sign-in explicitly, send the browser to `/oauth2/authorization/sotto` with a
URL-encoded `returnTo` of `/`, a request link, an organisation connection page, its catalogue or a published environment page. The destination
is bound to that browser's sign-in attempt. Request detail pages and their
membership checks arrive with the request workflow. The public shell and health
endpoint also work with sign-in disabled.

## Enable organisation connections

Enable Sotto sign in as described above. Set `SOTTO_ACCESS_SETUP_CALLBACK_URL` in
Sotto to the exact HTTPS URL of `/access/setup` on the registered Access host.
Mount a dedicated credential keyring in Access, readable only by its service
account. Set `ACCESS_CONNECTIONS_ENABLED=true` and
`ACCESS_CONNECTIONS_KEYFILE=/run/keys/access-credentials.properties`, then
restart Access. The existing sign in configuration can run independently.

Generate the keyring in a new private directory on the operator's secret volume.
For example, this creates a new file using a random 256 bit key and refuses to
overwrite an existing keyring.

```sh
(umask 077; set -C; { printf 'current=initial\ninitial='; openssl rand -base64 32; } > access-credentials.properties)
```

Back up the keyring through a separate secret store. Keep it separate from the
PostgreSQL dump and the deployment signing key. Each encrypted credential records
the key identifier it needs. To change the encryption key, add a new identifier
and key, set `current` to that identifier, then restart all Access instances
with the same keyring. Owners can rotate their organisation credentials through
Sotto to write replacements under the current key. Retain previous keys for
pending attempts, active credentials and any retained backups that need them.

An owner starts setup or rotation in Sotto and opens the returned link. Choose
**Complete setup** in Access. After confirmation, **View connection** opens
`/orgs/{org_id}/connection`. Access checks current membership with Sotto when a
signed in user opens that page. A confirmed disconnect pauses the workflow.
Reconnecting the same organisation preserves its tenant record.

Access retries interrupted verification or confirmation in the background and
offers **Retry setup** when the browser still holds the attempt. If the one time
code expired or its redemption response was lost before Access could save the
credential, start a new setup or rotation in Sotto. An unavailable status can
also mean the matching encryption key is missing after a restore. Restore the
matching keyring and restart Access to resume.

## Publish and discover environments

Open **Requestable environments** on the organisation connection page. A current
Sotto owner or admin can paste the environment link from the connected Sotto
instance or enter the environment ID. Use a link for the same organisation with
the path `/app/orgs/{org_id}/environments/{env_id}`. Enter the label members
should see, such as **Payments staging**.

Choose **Publish environment**. Access verifies ownership with Sotto and opens
the published page. Share its address with a teammate. The link restores the
page after sign in, and Access checks current membership before displaying
the label. Each catalogue page shows up to 12 publications whose environments
still belong to the organisation. The original project and environment names
stay encrypted in Sotto.

## Stop accepting requests

From **Requestable environments**, an organisation owner or admin can choose
**Unpublish** beside an environment. Check the pending and approved counts,
then choose **Confirm unpublication**. Access closes all requests still open
when you confirm, including requests submitted since you opened the preview.

Members can follow their existing private request links to see the closure
reason and any earlier review decision. Sotto grants stay in place. To accept
new requests later, publish the environment again from the catalogue. Earlier
requests keep their original labels and histories.

## Request access

Open a published environment link and sign in with Sotto. If you already hold
a grant, choose **Open in Sotto**. If nobody else can review, the page links
to Sotto so an organisation owner or admin can appoint a reviewer.

Choose **Request access for myself** to submit. The optional reason accepts
up to 500 characters and is visible to you and the organisation’s current
owners and admins. Keep credentials and other secrets out of it.

The request opens with **Pending** status and a dated history entry. Use
**Copy request link** to share it with a reviewer. Returning to the published
environment also shows a link to your open request. Access checks current
membership when someone opens the private link.

## Review or withdraw a request

As an organisation admin or owner, open **Review queue** from **Requestable
environments** or follow a private request link. The queue lists other members’
pending requests, oldest first. Choose **Approve request** or **Decline
request**. Reviewers can decide without holding the environment key.

When declining, you can leave a note of up to 500 characters. The note appears
with the decision in the private request history.

Approval records the decision. An admin or owner who holds the environment key
can then choose **Open environment in Sotto** and share it with the requester.
Use **Awaiting grant** in **Review queue** to find approved requests and open
their grant instructions.
If the last reviewer leaves while a request is pending, another eligible
reviewer can pick up the same request later.

The requester can choose **Withdraw request** while it is pending or approved.
The history keeps the submission, any earlier decision and the withdrawal.
Withdrawing leaves any grant already issued in Sotto in place.

## Follow a request after sharing

Access checks open requests even when everyone is signed out. If Sotto confirms
the grant, an approved request becomes **Fulfilled** and a pending request
becomes **Access already granted**. The private history shows when Sotto
confirmed the grant and keeps the original review decision. Choose **Open in
Sotto** to open the environment.

If the requester leaves the organisation, Access closes their open requests
when Sotto confirms their departure. After rejoining, they can submit a fresh
request through the published environment. An outage leaves requests open.
Checks resume after the organisation reconnects.

The worker checks up to 16 due requests per scan, oldest first. It waits five
seconds between scans. Each open request becomes due again after one minute
by default. Set `ACCESS_RECONCILIATION_INTERVAL` to change that interval.
For example, `2m` selects two minutes. The minimum is one second.
A slow upstream or a backlog can extend
the wait. Warnings report how many lookups were unavailable and how long the
oldest checked request was overdue.

## History retention

Self hosted Access keeps a request for 90 days after its terminal history
entry. This applies to declined, withdrawn, fulfilled and closed requests,
including **Access already granted**. Pending and approved requests stay open.
The same retention period applies after an organisation disconnects.

Set `ACCESS_HISTORY_RETENTION` to a duration such as `30d` to change the
period. The next expiry scan applies the setting to existing history.
With `0s`, every terminal request is eligible at the next scan. Access
checks the configured issuer once a minute and removes up to 256 eligible
requests per scan, including their reasons and history entries.

## Permanent organisation deletion

Access uses its deployment signing key to check Sotto for permanent deletion,
including for organisations whose connection credentials were revoked. A
disconnect pauses access. A pending deletion or unavailable status preserves
the organisation’s records under the normal history retention policy.

When Sotto reports a completed purge, Access disables the local connection
and records the confirmation before removing publications, requests, history
and connection credentials from its database. An interrupted cleanup resumes
from that confirmation. Each organisation normally becomes due for a status
check every 15 minutes. The worker handles up to 16 due organisations per scan.
The lifecycle scheduler has two workers so ordinary purges can proceed while
restore verification waits for Sotto. Request reconciliation, retention and
setup recovery use the application scheduler.

## Restore from backup

Restore Access into a fresh database with the guarded import. Each organisation
stays unavailable until Access checks its status with Sotto and removes expired
history. The self hosted recovery procedure supports backups up to 30 days old.
[Backup and restore runbook](docs/backup-restore.md)

## Organisation dashboard

Open **Organisation dashboard** from the catalogue to see your pending requests and approvals awaiting a grant. Owners and admins who can review also see their review queue totals and recent request activity. **Grant confirmed** records an observed Sotto grant in request history.

## Request notifications

Open **Notifications** from an organisation’s catalogue, review queue or **My requests** and turn on in-app notices for that organisation. Eligible reviewers see new requests that still need review. Requesters see their own approval and decline decisions. Each notice links to the protected request. Turning notifications off clears the preference, and a later opt-in starts a new inbox. After a backup restore, turn notifications on again for each restored organisation.

Opted-in reviewers also see one grant reminder digest for their organisation’s current UTC day. It covers approvals awaiting a grant for at least 24 hours whose current reconciliation check succeeded. Open **Awaiting grant** to follow up with a Sotto environment key holder. Operators can change the wait with `access.grant-reminders.initial-wait` or pause the digest with `access.grant-reminders.enabled=false`.

## Cloud pilot policy

For a pilot Access deployment registered against a Cloud issuer, set
`ACCESS_CLOUD_POLICY_ENABLED=true`. Keep the default for self hosted
installations. Access fetches the current decision from Sotto before protected
reads and actions. During the export window, authorised members can read
history and withdraw their own open requests. Reviews and new submissions
require collaboration eligibility. When a policy check is unavailable, Access
returns a retry message without showing request data.

On a compatible Sotto issuer, current owners and admins with Paid or renewal-recovery eligibility can publish an environment from its Sotto link or ID, edit its label and unpublish after previewing the pending and approved requests that will close. An issuer that omits a decision keeps the corresponding action disabled. Unpublication preserves request history and existing Sotto grants. [Cloud protocol gate](docs/protocol-gate.md#cloud-request-policy) · [Managed pilot operations](docs/cloud-pilot-operations.md)

## Licence

Sotto Access is licensed under the [Apache License 2.0](LICENSE).
