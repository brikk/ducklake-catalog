# DuckDB 2.0.1 preparation — November 20, 2026

**Status: dependency/fixture preparation, not full promotion or publication.**
The owner authorized DuckDB/JDBC upgrades while a separate Java Quack JDBC update
is in progress. That driver remains `0.13.0` until the owner supplies its candidate.
No sibling connector, published artifact, corpus source, semantic golden, writer
format or automatic migration is changed by this preparation.

## Verified release artifacts

| Component | Candidate identity |
|---|---|
| DuckDB JDBC | `org.duckdb:duckdb_jdbc:2.0.1.0` |
| Official CLI/server | `v2.0.1`, core `8d78114e90` |
| Signed DuckLake | `08089b16dc`, from core |
| Signed native Quack | `3bc63c01f8`, from core |
| Signed PostgreSQL scanner | `8b9d0bbe8d`, from core |
| Signed MySQL scanner | `e04d8eef94`, from core |
| Java Quack JDBC | `0.13.0` retained; separate update/qualification pending |
| Pristine maintained corpus | `417a9117f590e8141742ac0579d02f6a90162e37`, unchanged |
| Nested corpus DuckDB fixtures | `804b3f2070e3e604f1bcc7a1fbbf9f9ebc2fafbd`, unchanged |

The corpus remains the existing regression input, not a claim of matching the new
extension source. Frozen preview/layout fixtures, source-file digests and historical
wire/provenance goldens remain unchanged. The active release lock moves to 2.0.1.

SHA-256:

- JDBC JAR, independently published Central sidecar:
  `3f55cea5cac918c8b4f0519be019f2323fffbdc482dfcd5f73f54189ba9ad5ce`.
- Linux amd64 CLI archive, matched against the GitHub release asset digest:
  `b676268be4d39e4e41a904442c9796c9914e645cc085c7505f048f2c992b5eca`.
- Extracted amd64 CLI:
  `47d96c334a04beb3b6b9d6571eb49b97af9f6ab2d4f96d4d8eb9a3f406962117`.
- Linux arm64 CLI archive, matched against the GitHub release asset digest:
  `84e37891fcc45c887e30220f51a4914995cd8174139e87f8efd311ac83c956a7`.
- Extracted arm64 CLI:
  `d889f0b27a8f601ec6a83b76806509de8269c0d9f07966cd6d9460ef07a07627`.

Both archives were downloaded and hashed; only amd64 was executed. The amd64 CLI
loaded the four signed extensions above with `allow_unsigned_extensions=false`.
DuckDB's release applies patches to its DuckLake source pin, so that extension hash
alone is not the complete patched-build identity. Preserve the exact core release,
signed binary provenance and checksums rather than substituting a source build.

Local evidence is under `/tmp/opencode/duckdb-2.0.1-upgrade/`.

## Confirmed compatibility blocker: native Quack READ_ONLY

The shipped native Quack extension refuses `ATTACH 'quack:…' ... (READ_ONLY)`.
The existing opt-in `jdbc:duckdb:quack:` final-1.1 reader deliberately uses this
metadata-only attachment. Its initializer therefore fails on 2.0.1. A standalone
CLI witness reproduces the refusal before attempting a connection:

```text
READ_ONLY is not currently supported for Quack databases
```

This is deliberate upstream behavior ([Quack #329](https://github.com/duckdb/duckdb-quack/pull/329)):
the old option did not actually prevent server-side writes. It is not safe to
describe dropping that option as restoring enforced read-only access.

Do **not** remove `READ_ONLY`, retry with `READ_WRITE`, bootstrap DuckLake while
opening a reader, or rewrite the existing positive read-route tests into skips.
The new negative regression pins this fail-closed behavior; it is not successful
qualification of that route. The default-off native Quack 1.0 read/write initializer
is a different path and retains its own tests.

This is independent of the pending **Java** Quack JDBC update. The driver update
alone cannot make the native storage extension enforce a read-only attachment.
Resolve or explicitly decide the supported route boundary before promotion.

## Qualification scope

Focused release-binary/provenance, shared-CTE runtime-filter correctness,
local/native-Quack 1.0 writes, PostgreSQL/MySQL metadata, counts/history and getter
regressions were run. The positive native read-route failure is preserved separately.
Parked TIME conversion failures, the full corpus, complete Java/runtime transport
qualification and downstream connector adoption are not waived by this preparation.

The new Java Quack driver must be adopted and qualified separately when supplied,
including no embedded DuckDB in its dedicated reading JVM, transaction reuse,
early close, uncertain POST/COMMIT behavior and mixed client/server compatibility.
All DuckLake 1.1 writes/migration and development REST/tags stay disabled.

## Focused results on the candidate

- **67 catalog tests pass**, zero failures/errors/skips. This covers the published
  JAR/core/signed extension witnesses, the shared-CTE wrong-results reproduction,
  local and native-Quack 1.0 writes/concurrency, local opt-in 1.1 reads, PostgreSQL/
  MySQL legacy count/history APIs, native whole-file-delete statistics and explicit
  ANALYZE/rewrite recovery. It does not include the pending direct-Java driver tier
  or hide the native opt-in read-route failure.
- **28 focused replay/JDBC tests pass**, zero failures/errors/skips: exact runtime
  digest, bounded isolated native-getter cases, tuple/container/NULL rendering and
  floating-point text portability. Corpus SQL/goldens are unchanged.
- On actual **Java 17.0.2**, all four public-JDBC child modes pass: tuple-list,
  tuple-objects, nested-fallback and controls. These are bounded smoke probes, not
  full Java 17 catalog/transport certification.
- Both affected module Detekt tasks pass with the owner's existing uncommitted
  advisory-policy edits; those four policy/documentation files are left untouched.
  Catalog `checkAbi` scans **7,905 classes / 17 artifacts**, all at the Java 17
  bytecode floor or below.
- The independent Quack qualification source set compiles against the staged
  artifacts, but its Java-driver tests are not executed pending the owner's update.

Evidence subdirectories: `catalog-final/`, `replay-focused/`, `java17-getters/` and
`strict-gates/` under the temporary evidence root above. Earlier focused results
(`catalog-focused/`, 56 passing cases) are retained separately.

## Unchanged strict gates rerun, including failures

| Task / boundary | Tests | Pass | Fail | Skips |
|---|---:|---:|---:|---:|
| `upstreamR02NativeTest` | 3 | 3 | 0 | 0 |
| `upstreamR04NativeTest` | 1 | 1 | 0 | 0 |
| `upstreamR03NativeTest` | 1 | 0 | 1 | 0 |
| `upstreamMySqlNativeTest` | 4 | 0 | 4 | 0 |
| `final11MySqlNativeTest` | 6 | 1 | 5 | 0 |
| Positive native-Quack read metadata/hierarchy case | 1 | 0 | 1 | 0 |

R02 and R04 now pass their original pristine native cases, with only runtime
identity assertions retargeted. That is meaningful scoped upstream progress, not
automatic closure of every read/migration/consumer acceptance item.

R03 still loses interval microseconds on flush (`123456` becomes `123000`).
MySQL's timestamp-microseconds case now passes, but migration, STRUCT, retyping,
JSON, exact HUGEINT and the four pristine scanner/lifecycle cases remain failing.
The native-Quack positive reader still fails pool initialization on `READ_ONLY`;
the separate negative witness is not counted as a replacement pass.

The strict combined invocation exits nonzero, as it must. No expected-value
rebaselining, source/corpus repin, new skip, read/write fallback or capability
expansion was used. A full sweep was not run; full promotion/CI remains blocked
on the supported native read-route decision and the pending Java driver work.
