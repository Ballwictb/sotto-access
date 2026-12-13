# Qualify the Cloud Access pilot

Use the paired gate and a private staging deployment to collect evidence for the release decision. The Sotto release owner approves the pilot. The Cloud operator applies the approved admission list, and a current owner of each admitted organisation confirms its opt-in.

## Identify the candidate pair

Take the Sotto source revision and canonical contract from [the Cloud pin](../contracts/sotto/cloud/revision). This revision includes the Cloud pilot entry. Take the Access source revision from the same CI run that builds the image and runs the protocol tests. The managed Compose smoke test checks that the packaged JAR matches the build and verifies the effective Cloud configuration. The paired image gate runs that same image through Cloud opt-in, export and expiry. Record the registry digest of each image actually deployed for hosted qualification. [Sotto pilot entry](https://github.com/getsotto/sotto/pull/940)

To hand the tested Access image to a staging operator, dispatch CI on `main` and wait for both jobs to pass. Download the artifact for that run and attempt. The artifact contains the compressed Docker image, the checksums and a manifest with the Access commit, Sotto pin, contract checksum, image ID and platform. GitHub retains it for seven days. [Candidate CI workflow](../.github/workflows/ci.yml)

```sh
gh workflow run ci.yml -R getsotto/sotto-access --ref main
```

Set `run_id` to the ID of the dispatch you started. Wait for it to pass before
downloading and loading the image.

```sh
(
  set -e
  gh run watch "$run_id" -R getsotto/sotto-access --exit-status
  attempt=$(gh run view "$run_id" -R getsotto/sotto-access --json attempt --jq .attempt)
  gh run download "$run_id" -R getsotto/sotto-access \
    --name "access-cloud-candidate-$run_id-$attempt" --dir access-cloud-candidate
  cd access-cloud-candidate
  shasum -a 256 -c SHA256SUMS
  docker image load --input access-image.tar.gz
  cat candidate.json
)
```

Confirm the target matches the platform in the manifest and use the recorded Access commit when taking the deployment files. The CI runner builds one native Linux image and verifies the ID reported after reloading the archive. If the private deployment uses a registry, copy the loaded image to the staging registry and record its registry digest separately.

Use the [base Compose file](../deploy/compose.yaml), [Cloud overlay](../deploy/cloud.compose.yaml) and [backup lifecycle rule](../deploy/cloud-backup-lifecycle.json) from that Access revision. Record the configuration revisions, effective history duration, bucket lifecycle and admission list in the private evidence record. Keep the list empty at initial startup and use disposable organisations for the rehearsal. [Managed pilot operations](cloud-pilot-operations.md)

## Run the acceptance matrix

Run the default Maven verification, the Cloud eligibility gate, the packaged Cloud candidate gate and the Cloud restore gate from a clean Access checkout. CI runs these against disposable databases and the pinned Sotto issuer. Use the same candidate pair and checklist for hosted qualification. [Protocol gate commands](protocol-gate.md#cloud-request-policy)

| Check | Expected evidence |
| --- | --- |
| Owner opt-in and member launch | A current eligible owner completes the setup handoff, then a current member opens that organisation's Access connection page. |
| Opt-out | Admission alone supplies no launch link. An admitted organisation with matching roles stays disconnected at its owner’s choice. Its catalogue exposes no publications. |
| Two active organisations | Independent owners confirm setup before their fixture catalogues are seeded. With matching labels, distinct requesters submit and a shared reviewer sees exactly one request in each organisation's queue. Each requester is denied the other organisation's catalogue, queues and request history. Grant access in Sotto and observe fulfilment in one organisation. Stop Access, remove that organisation’s admission and grant access in the other organisation. After restart the survivor remains usable through the other organisation's pause and disconnection. Readmit and reconnect the paused organisation, then verify both histories contain one fulfilment each and both grants retain their distinct payloads. Run the source and packaged scenarios in both actor orders. |
| Organisation and credential scope | A person who belongs only to that organisation cannot open another organisation's shared request link. Sotto rejects a bearer issued for the connected organisation when used against the other organisation. |
| Requests, review and eligibility | A current member submits for themselves and can share the request link. A current admin reviews. In the export window both retain the history their role or relationship permits. Submission and review are blocked. Only the requester can withdraw. Beyond the window protected history and withdrawal are blocked. Unavailable eligibility hides request data. |
| Grant observation and outages | While Access is stopped, issue grants in Sotto against one approved and one pending request. Confirm the recipient can read the issued grants. After Access restarts, the first becomes **Fulfilled** with its approval intact. The second becomes **Access already granted**. An outage of Sotto hides protected history and the same Access session can read it after Sotto returns. |
| Pause and revocation | Clear admission and verify that the launch route and protected history are unavailable. Reapply admission and verify that the launch route returns. Stop Access and test that Sotto refuses disconnection by an admin. A current owner whose export window has ended can disconnect while Access is down. Verify the prior credential is refused and Sotto reports the connection as disconnected. |
| Retention and deletion | The fixed 90 day window expires closed history in connected and disconnected organisations. Recover a dump taken before an authoritative permanent deletion. Verify the deleted organisation is purged, a disconnected organisation loses its archived credential, a verified survivor drops expired history and retains its own publication and archived connection binding until owner rotation, and an unverified survivor stays guarded. [Guarded restore gate](protocol-gate.md#backup-restore) |
| Snapshot storage | Run the read-only backup bucket check to verify the effective policy and inspect live and noncurrent generations. Rehearse the daily inventory and removal procedure to keep dumps within 30 days. Exercise download by object generation and rejection of an expired dump through the Cloud restore command. The automated rehearsal runs the actual restore command from a Storage CLI fixture through PostgreSQL and Sotto. Record the hosted bucket settings, expiry and recovery results for the deployed pilot. [Backup operations](cloud-pilot-operations.md#keep-backups-within-the-recovery-window) |

On a compatible Sotto and Access pair, sign in as an eligible owner or admin after opting in. Open the organisation’s catalogue and publish the approved environment using its Sotto link or ID. Edit the publication to verify that the catalogue and new requests use the new label and existing requests keep their original label. Older issuers that omit catalogue permissions continue to use existing publications. The packaged Cloud gate exercises publication from an empty catalogue, a label edit, and unpublication with separate pending and approved counts. Confirm an export-only actor cannot submit the preview, and verify that republishing leaves the original requests closed. [Cloud pilot policy](../README.md#cloud-pilot-policy)

## Approve, pause and recover

Record the outcome and evidence for each check with the candidate digests, testing environment, date, and any remaining gaps. Keep credentials, request reasons, archive paths and organisation identifiers out of public evidence. Report whether people discover requests through the queue and shared links, and record any missed reviews for the next product decision.

Before first admission, the release owner reviews the hosted backup and recovery evidence and approves the organisation list. The operator verifies service health and starts with that list. Each organisation's owner chooses whether to connect. Record the owner and channel for communicating a pilot outage or pause.

To pause, empty the admission list and recreate Sotto while retaining the pilot flag and issuer registration. Verify launch and protected history are unavailable and an owner can still disconnect. Stop the Access service for an Access incident or database cutover and keep its database and keyring for recovery. Sotto continues to own grants. After a restore, check authoritative purge receipts and the guard for each organisation before returning approved organisations to the admission list. [Pause and recovery procedure](cloud-pilot-operations.md)
