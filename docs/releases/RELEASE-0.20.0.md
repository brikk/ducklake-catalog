# DuckLake catalog 0.20.0 — bounded maintenance and planning

Use 0.20.0 together for the catalog, its test fixtures, the replay harness and
SLT. The runtime remains Java 17 or newer with application-supplied drivers.
The maintained engine is DuckDB 2.0.1 / JDBC 2.0.1.0. Legacy writes and the
limited, opt-in final-1.1 reader keep their existing format boundaries.

## Upgrading

- The new [cleanup pages](../FILE-REFERENCE-NAMESPACES.md) distinguish all
  scheduled ownership, eligible deletion requests and protected requests.
  A file may have both eligible and protected requests. Use one cutoff and
  one read session for the complete decision, limit total work and acknowledge
  exact tuples only. Plan physical cleanup when writers and readers are
  coordinated; a read session does not lock storage.
- [Active-file paging](../READ-FILE-PAGES-1.1.md) now works in legacy read
  sessions. Snapshot-scoped partition pages retain absent legacy spec IDs.
  By-ID name maps use bounded lookups and a consistent view.
- Views, tags, comments, owner paths and active partition layouts now have
  explicit size limits. Oversized inputs can be refused where older releases
  would try to materialize them. Consumers must treat refusal as an incomplete
  plan, never as an empty table or permission to delete.
- Deploy matching connector and catalog builds on all nodes. See the
  [consumer notes](../../dev-docs/CONSUMER-NOTES-0.20.md) for the staged
  integration and cancellation boundaries.

## Experimental release exception

DuckDB JDBC 2.0.1.0 still cannot represent `TIME '24:00:00'` as a Java
`LocalTime` ([duckdb-java#448](https://github.com/duckdb/duckdb-java/issues/448)).
As for 0.19.0, the owner approved the six exact end-of-day conversion failures
in `data_inlining/data_inlining_types.test` and `types/all_types.test` for
this tag. The full corpus still runs and reports them. Other failures, crashes,
changed diagnostics and partial matches do not qualify. No data is rewritten
as midnight, and no general exemption applies to later releases.
