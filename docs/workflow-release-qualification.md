# Sotto Access v0.2.0 workflow release qualification

The v0.2.0 candidate adds My requests, the organisation dashboard, opt-in in-app request and decision notices, and a daily digest for overdue grants. A decision and a grant are distinct events. Sotto continues to manage identity, membership and environment keys. Email and other external notification delivery are deferred.

## Supported pairing

Use Sotto v0.12.0 for the self-hosted release. Its signed Access v1 contract at revision `50a45a74c138933aaa862f5265ac21b8b4e1efeb` matches the copy in `contracts/sotto`. The readiness and grant status routes in that release support the self-hosted workflow. Cloud eligibility and catalogue management use the separate Cloud contract at `5c10f98ce2d279f54213ace2cb0528b24ce17bd9`. Cloud deployment and admission are operated separately. [Installation and compatibility](self-hosting.md#choose-a-compatible-pair) · [Cloud pilot operations](cloud-pilot-operations.md)

| Published artefact | Immutable reference |
| --- | --- |
| Access v0.1.0 upgrade and recovery baseline | `ghcr.io/getsotto/sotto-access@sha256:faa8d9fa6d22cffe8b9f0da3bd77c796fde078076f42c857c7b3c3b9939718c3` |
| Sotto v0.12.0 server | `ghcr.io/getsotto/sotto-server@sha256:bfe14c34ffa6c48d1f3f991c0e5379adfee386f95a8a65f394d1d888a89db10e` |
| Sotto v0.12.0 web and Caddy | `ghcr.io/getsotto/sotto-web@sha256:a505c03b5bb2f92407df87b298030a5d43306077c9e67bed563940a6d9d9e102` |

The rehearsal uses Java 25, Spring Boot 4.2.0, PostgreSQL 16, Flyway 12.11.0 and PostgreSQL JDBC 42.7.14. A fresh database reaches schema 12. The v0.1.0 upgrade applies migrations 11 and 12 to the existing schema 10 database.

## Verification

- Maven passed 199 unit tests and 49 PostgreSQL integration tests. The 25 JavaScript tests and both Compose image smoke checks passed.
- The upstream release verifier checked the signed OpenAPI asset and both Linux architectures for the published Sotto server and web images.
- The packaged self-hosted gate passed the fresh installation and in-place v0.1.0 upgrade. It exercised sign-in return, retained decisions and publications, withdrawal, recipient sharing after approval, direct sharing before review, and tenant isolation. The fresh run exercised the opt-in grant digest. The upgrade run kept the digest paused and ordinary notifications available.
- The self-hosted application, connection, catalogue, purge and guarded restore gates passed against the pinned Sotto issuer.
- The upgrade gate restored the pre-upgrade schema 10 archive with the guard into a fresh database and reopened retained history on the published v0.1.0 image with the original keys.
- The Cloud eligibility, Cloud guarded restore and packaged Cloud gates passed against the pinned Cloud issuer. They exercised the authenticated workflow, pilot isolation and a staged archive recovery.

The local rehearsal image `sotto-access:workflow-v020` had manifest digest `sha256:cf715d694aec47023361071e98ae2f5371dea3a9dedf46374576e395499581b6`.

## Publication

Publish only after qualification of the final release revision. Use the version-matched release workflow to build the Linux amd64 and arm64 manifests and record the published Access digest alongside the two Sotto digests. Retain the v0.1.0 image and a verified pre-upgrade archive with the corresponding keys for recovery. [Release procedure](protocol-gate.md#qualify-the-packaged-pair) · [Upgrade and recovery](self-hosting.md#upgrade-and-recover)
