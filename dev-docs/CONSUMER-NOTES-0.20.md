# 0.20 planning and maintenance qualification

These changes require a coordinated catalog upgrade. Deploy the matching catalog
on every coordinator and worker before using the new connector paths. The API
extensions require `0.20.0`; qualify the published artifacts independently of
the staged build. DuckLake 1.1 writes and automatic migration remain disabled.

## Maven Central receipt

Release `v0.20.0`, commit `1a663ee654e00eb9b073c07a56d690f20af8c3c1`,
[verification and publication](https://github.com/brikk/ducklake-catalog/actions/runs/49065883048).
On 2026-12-13 all three POMs and Gradle metadata files matched the published
coordinates. All four JARs matched the tag build byte-for-byte and their Gradle
metadata checksums. The full corpus reported 19,881 passes, 12 record skips
and exactly the six [documented TIME24 failures](../docs/releases/RELEASE-0.20.0.md).
The exception was removed from development after the tag.

```text
079a7c847279ddfc09c9d01338aeaabf6d5643f5d318fe378924619bb5aa1c8b  ducklake-catalog-0.20.0.jar
2103160396b6e8f1f9f5db856eb29d8e0af2c933c9e70a38e8689f972be96d85  ducklake-catalog-0.20.0-test-fixtures.jar
2b55d2ffcb0f41718f5fec5356ec106213fa622aa93922680fd64030e67d06f9  ducklake-test-corpus-replay-0.20.0.jar
d48d254b5b422e44e64b21e90902e53f5fd372f0df9dc2da8633985776c5a3d1  slt-format-0.20.0.jar
```

## Maintenance

Use [the three scheduled queue projections](../docs/FILE-REFERENCE-NAMESPACES.md)
for distinct purposes. Orphan detection must protect the whole queue, including
undated rows. Scheduled cleanup must use a single `olderThan` value to select
eligible tuples and protect paths with **any** ineligible request. A path can be
in both projections. Resolve catalog-root-relative queue names separately from
table-relative retained data and delete files, including historical owners.

Compute a complete, bounded plan in a pinned view. Count every returned entry,
including repeated paths, before deduplicating. A budget exceeded during
enumeration must stop the operation before storage deletion. Acknowledge only
the exact selected tuples for successful deletions or known obsolete requests.
Treat an ambiguous directory overlap as deferred, not as permission to delete.

A snapshot is not a file lease. A fresh head check can detect a commit during
listing but cannot serialize publication against deletion. Coordinate cleanup
with imports, writers and long-running readers, including other engines.

## Planning

- [Active-file pages](../docs/READ-FILE-PAGES-1.1.md) support legacy scans
  inside an owned read session. Use `getActiveFilePartitionValuesPage` with
  the same snapshot to read selected active files and preserve a missing legacy
  partition ID. The unscoped by-ID API still requires the recorded spec ID.
- JDBC point-owner reads and active partition layouts now refuse oversized
  metadata. Name-map reads page both by mapping and by column. Views, tags
  and comments enforce SQL and total text limits. Refusal is not an empty plan.
- The query budget is local to the process that owns it, not cluster-wide.
  Trino's normal 1.0 split limits are separate from the opt-in 1.1 adapter.
  Doris continues to refuse unsupported inline/history shapes. Its synchronous
  API30 path cannot currently propagate every engine cancellation to JDBC.
  See [statement controls](../docs/READ-SESSION-CONTROL.md) for deadline scope.

## Conformance

Use positive engine mirror counts, not setup statements or DuckDB-only results,
to qualify replay. Trino's starter run requires 31 mirrored passes across the
tracked directories. Doris requires at least 10 for the starter selection and
100 for the full campaign. Selected runs have a positive floor. Unit tests of
these thresholds are not evidence of a live Doris FE/BE run.
