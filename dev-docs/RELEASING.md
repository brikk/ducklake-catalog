# Release process

## Verify before publishing

Verify the exact intended commit, versions, coordinates and compatibility notes
before publication. Keep root, modules and actual Maven publications on the same
version; test-fixture artifacts inherit the catalog publication version. The release
tag must match it.

Both publication workflows call the same required verification workflow as CI.
They request full-corpus execution, wait for success, then check out its emitted
full `verified_sha` rather than a mutable branch/tag. Before credentials reach the
upload step they recheck the checkout and evaluated version manifest. Release
publication also fetches/rechecks the tag's commit, refusing a moved tag.
No success proof is emitted after a failed required check.

The reusable workflow runs maintained `check`, the independent Java Quack reader
on Java 17 and 25, and the requested full corpus. The six [known end-of-day
conversion cases](../docs/releases/RELEASE-0.21.0.md) are a standing
[upstream watch](TODO-UPSTREAM-FOLLOWUPS-2026-10-13.md#end-of-day-time-watch).
`TestIdentityControl` excludes only matching source coordinates and the exact
JDBC diagnostic from its failing assertion. Raw results still report them.
All other failures and crashes block publication.
Deferred native producer tasks outside the declared supported scope stay separate.

The [build guide](CONTRIBUTING.md) covers full checks. Review consumer-facing
changes in [docs](../docs/README.md), especially retry/cleanup and migration contracts.

## Publishing

- **Snapshot:** a push to `main` at `*-SNAPSHOT` triggers
  [publish-snapshot.yml](../.github/workflows/publish-snapshot.yml), which verifies
  that exact SHA before upload. Snapshot publication is restricted to main and
  serialized without interrupting a running upload.
- **Release:** set root/module versions to a non-SNAPSHOT value, commit the release,
  and push a matching `v<version>` tag. [publish-release.yml](../.github/workflows/publish-release.yml)
  uploads an **AUTOMATIC** Central Portal deployment. The portal validates/releases
  it without a manual Publish click; the workflow does not wait for that result.
  Manual release dispatch requires the explicit existing `release_tag`, such as
  `v0.19.0`; a branch-selected dispatch cannot silently release HEAD.
  Then advance `main` to the next `-SNAPSHOT`.
- **Stuck deployment:** [publish-pending-deployment.yml](../.github/workflows/publish-pending-deployment.yml)
  supports explicit `status` or `drop` by deployment UUID, defaulting to status.
  Unchecked `publish` by ID is disabled: an ID/Portal validation alone does not
  prove the payload belongs to a verified SHA. A future recovery promotion needs
  an authenticated deployment-to-SHA/artifact receipt, not a caller-typed SHA.
  Inspect the actual deployment before authorizing a destructive action.

Workflows read the Central Portal token and PGP key from organization
`KOTLIN_TOOLCHAIN_*` secrets, mapped to vanniktech `ORG_GRADLE_PROJECT_*` properties.
Do not log credentials or put them in documentation/URLs.

## Confirm the outcome

Check CI and publication independently. Verify public Maven metadata and downloadable
POM/JAR/Gradle metadata for all artifacts, including catalog test fixtures. Record
the exact snapshot coordinate or stable version and commit SHA. Do not announce a
release merely because an upload completed. Commit permission is not push/tag/
publication permission; require the user's explicit authorization.

## Local control validation

`writePublicationVersions` reports evaluated Gradle project and Maven publication
versions to `build/publication-versions.tsv`; `.github/scripts/publication_guard.py`
rejects missing/drifting modules/publications, a wrong channel/ref/tag or checkout.
Run the side-effect-free Python tests in `.github/scripts/` (PyYAML 6.0.3 is the
workflow-test dependency). Local checks and actionlint validate the graph, not an
actual remote GitHub Actions execution or Maven upload.

November 21 local validation: **14 Python guard/graph tests pass**, actionlint
1.7.12 accepts all five changed workflows, and the evaluated eight-record manifest
passes the main/SNAPSHOT preflight at `0.19.0-SNAPSHOT`. No credentials, remote
workflow dispatch, Maven upload or pending-deployment action was used.

CI concurrency separates event kinds and manual exhaustive runs, so a push cannot
cancel nightly/manual full verification. Fresh publication verification deliberately
duplicates CI work rather than trusting an unrelated successful run. If branch
protection names the former direct job, review the new reusable-job check context.
Protect release tags as well; no workflow can make a Git tag move and a Maven upload
one atomic operation.
