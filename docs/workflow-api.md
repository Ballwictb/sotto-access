# Read Access workflow records

The v1 workflow API is off by default. Enable `access.workflow-api.enabled=true` on Access with organisation connections enabled, and enable read delegation on its registered Sotto issuer. For Compose, set `ACCESS_WORKFLOW_API_ENABLED=true` in the Access service environment and recreate that service. The browser remains available while the API is off. [OpenAPI contract](../contracts/workflow/v1.openapi.yaml) · [Sotto issuer setup](https://github.com/getsotto/sotto/blob/7b78b1e463ed9764e66b0c962a495d1df354ba46/deploy/ACCESS-ISSUER.md#delegate-workflow-reads-to-the-access-cli)

Send the opaque Sotto delegation in the Authorization header. Each request checks current token expiry and revocation as well as organisation membership, Cloud eligibility and request visibility. Browser cookies carry no API authority. Lists omit request reasons. History includes private fields only for the requester or a reviewer allowed to read it. An export-only owner or admin can read existing history and queues with `reviewAllowed: false`.

| Result | Meaning |
| --- | --- |
| `400 invalid_request` | Invalid organisation identifier, state or cursor. Restart pagination after a cursor error. |
| `401 invalid_token` | Missing, invalid, expired or revoked delegation. Authorise again. |
| `403 forbidden` | Current membership, role, connection or history eligibility is unavailable to this person. |
| `404 not_found` | This request is missing or hidden from the caller. |
| `404 unsupported_version` | The requested workflow API version is unavailable. |
| `503 unavailable` | Access could not obtain a current upstream or database decision, or the per-instance limit of eight concurrent workflow reads was reached. The client can retry. |

## Pagination and compatibility

Lists return up to 12 items. Copy `nextCursor` unchanged into the next call with the same organisation, collection and state. A catalogue page can contain fewer visible items than Access scanned. Continue when a cursor is present, even if the page is empty. The cursor seeks from the previous page's last sort key and identifier, so removal of that row needs no restart. Results reflect current data. Concurrent changes to sort keys or membership can change what appears.

Use the version in the URL. Additive response properties can appear within v1, so clients should ignore fields they do not recognise and handle unfamiliar workflow states. Breaking changes require a new version. This opt-in API has no published compatibility interval until the supported client release.

## Development example

With a short-lived token from a disposable issuer and the target Access HTTPS origin in `ACCESS_ORIGIN`, fetch the first page of your open requests. The example reads only the fields it needs.

```sh
printf 'Authorization: Bearer %s\n' "$ACCESS_WORKFLOW_TOKEN" |
  curl --fail-with-body --silent --show-error --header @- \
    "$ACCESS_ORIGIN/api/workflow/v1/orgs/$ACCESS_ORG/my-requests" |
  jq '{items: [.items[] | {id, label, state}], nextCursor}'
```

For the paired development gate, check out Sotto at the revision in `contracts/workflow/sotto-revision` and run `scripts/run-protocol-gate --workflow /path/to/sotto /path/to/caddy`. The gate enables delegation and uses disposable databases and mock sign-in. [Gate setup](protocol-gate.md#run-locally)
