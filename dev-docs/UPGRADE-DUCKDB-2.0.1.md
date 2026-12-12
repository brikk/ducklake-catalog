# DuckDB 2.0.1 preparation — November 20, 2026

**Status: dependency/fixture preparation, not full promotion or publication.**
The initial preparation commit `777f777` retained Java Quack JDBC `0.13.0` while
the owner verified the driver. The owner then confirmed that existing `0.14.0`
works without a driver implementation/release change and approved adopting that
pin and its provenance in this catalog. The current candidate uses `0.14.0`.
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
| Java Quack JDBC | `dev.brikk.duckdb:quack-jdbc:0.14.0`, owner-verified existing release |
| Pristine maintained corpus | `1f386d5185002281360be5b51771da273a72f1d5` (DuckLake v2.0 branch matching DuckDB 2.0.1; previously `417a9117f590e8141742ac0579d02f6a90162e37`) |
| Nested corpus DuckDB fixtures | `804b3f2070e3e604f1bcc7a1fbbf9f9ebc2fafbd`, unchanged |

The corpus submodule was subsequently advanced to pristine upstream
`1f386d5185002281360be5b51771da273a72f1d5` (see December 12 section below).
Frozen preview/layout fixtures and historical wire/provenance goldens remain unchanged.
The active release lock moves to 2.0.1.

SHA-256:

- JDBC JAR, independently published Central sidecar:
  `3f55cea5cac918c8b4f0519be019f2323fffbdc482dfcd5f73f54189ba9ad5ce`.
- Java Quack JDBC 0.14.0 JAR, independently published Central sidecar:
  `e6a80070c66129e54d70fcd29d3693be6dd5dd0160176136f1c42034137bf8a5`.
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

This is independent of the **Java** Quack JDBC 0.14.0 adoption. The driver update
alone cannot make the native storage extension enforce a read-only attachment.
The owner subsequently chose Java Quack by default, with native transport requiring
an explicit URL. The current 0.19 opt-in metadata reader rejects the native route
with a domain exception before pool/network initialization. Native legacy 1.0
read/write remains available with the read opt-in flag off. This resolves the
supported-route decision, not the native extension's missing read-only capability.

## Qualification scope

Focused release-binary/provenance, shared-CTE runtime-filter correctness,
local/native-Quack 1.0 writes, PostgreSQL/MySQL metadata, counts/history and getter
regressions were run. The positive native read-route failure is preserved separately.
Parked TIME conversion failures, the full corpus, complete Java/runtime transport
qualification and downstream connector adoption are not waived by this preparation.

Java Quack adoption is verified separately, including no embedded DuckDB in its
dedicated reading JVM, transaction reuse and early close. The driver owner's
verification does not automatically certify the catalog's complete consumer/route
matrix or close unrelated native gates.
All DuckLake 1.1 writes/migration and development REST/tags stay disabled.

## Initial focused results on the candidate (`777f777`, Java driver 0.13.0)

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
on the remaining complete qualification. The later owner-approved native route
narrowing is recorded below; the original failure above remains historical evidence.

## Owner-approved Java Quack JDBC 0.14.0 adoption

The owner confirmed 0.14.0 was verified without a driver change and explicitly
approved moving the catalog's 0.13.0 pin/provenance to that existing release.
No driver repository, catalog production implementation, public record or wire
golden changed. The downloaded JAR matches the Central SHA-256 above; its 154
classes have maximum classfile major 61 (Java 17).

Final scoped verification:

- **20 integrated catalog/Java-Quack cases pass**, zero failures/errors/skips:
  driver metadata, direct transport, opt-in backend reads, count/history and native
  whole-file statistics. These executed on the default Java 25 test runtime in the
  initial adoption run; unchanged inputs made that task up-to-date in the final run.
- **95 independent Quack cases pass on actual Java 17.0.19+10**, zero failures/
  errors/skips. The reading JVM explicitly lacks DuckDB JDBC; the CLI/server is
  the checksum-verified 2.0.1 binary with signed DuckLake/Quack and protocol 3.
  This covers ordinary transactions, early close, rollback/error recovery, scoped
  1.1 values/evolution/defaults, raw metadata and genuine legacy migration fixtures.
- Catalog Detekt and the Java 17 bytecode-floor check pass with the same existing
  advisory policy; no baseline/policy edit was added. Full sweep/corpus/downstream
  rollout and the separate native READ_ONLY route remain unqualified.

The first Java 25 independent run had **94 cases / 3 failures**, retained under
`quack-0.14-initial/`. These were native-upgrade fixture assumptions, not accepted
as passes: metadata-file ATTACH warnings polluted CLI JSON, and fixed native
DuckLake now rejects the formerly accepted non-literal struct-field ALTER.
The fixture adaptation:

- Uses explicit `(TYPE duckdb)` when intentionally attaching the metadata file.
  The JSON parser remains strict, with an added rejection assertion for ANSI text;
  it does not strip warnings or ignore arbitrary output.
- Requires the native ALTER to reject atomically. A separate explicitly authored
  old metadata shape retains the exact reader rejection rather than dropping that
  negative regression.
- Requires the genuine R04 migration to clear unsafe bounds, as the unchanged
  pristine native test already specifies. An explicitly authored unconverted bound
  then retains the conservative-reader/pruning assertion.

No upstream SQL/golden/hash, production guard, native READ_ONLY initializer or
default-off policy was relaxed. The temporary Java 17 launcher init script and
final XML receipts are under `quack014-java17.init.gradle` and `quack-0.14-final/`
in the evidence root. Two intermediate harness invocations stopped before tests
(Detekt nesting and included-build init configuration); no stale XML from them is
counted as new verification.

## November 21: owner-approved remote route contract

For the unreleased 0.19 reader, Java Quack (`jdbc:quack://`) is preferred.
`jdbc:duckdb:quack://` remains an explicit native opt-in for legacy 0.4/1.0
read/write, but is unsupported with `enableFinal11Reads=true`. That combination
throws an actionable `DucklakeInvalidOperationException` before pool or network
initialization, without echoing a password/URL or attempting READ_WRITE/Java fallback.

This is a concrete, owner-approved narrowing of the previous optional native 1.1
reader contract. Former native 1.1 positive matrix axes are retired from the
supported matrix; their shared value/query assertions stay unchanged on supported
routes. `TestQuackTransportPolicy` pins the explicit unsupported-mode contract.
Native legacy 1.0 suites remain positive, including the split mixed read-error
contract. Four pristine corpus mirrors now explicitly name/assert Java Quack;
their SQL, goldens, digests and positive mirror-count requirements are unchanged.
No assumption skip, default-on 1.1 read, native read/write fallback or 1.1 write
enablement was introduced. Both consumers must review their URL/flag choice.

The focused route-policy/native-legacy/local/Java suite passes **40 tests**, zero
failures/errors/skips. A six-case pristine replay run passes five and retains one
native row-group-layout golden failure at `metadata/row_group_count.test:115`
(`200,1` expected; `200,2` observed). A standalone native CLI reproduction confirms
the produced Parquet footer also has two row groups and all 200 rows/sum 19900;
this is not a fabricated JVM metadata count. The old golden has not been changed,
skipped or accepted as a pass. Read-matrix closure remains pending that compatibility
finding and the other separately recorded gates.

## November 21: exact TIME 24:00 recheck — still blocked

The unmodified identity-control test was rerun on JDBC **2.0.1.0**, selecting
`-Dducklake.corpus.dirs=data_inlining,types`. It discovered 96 files and ran 89:
**1,471 records passed, six failed**, no record skips; 524 oracle/golden query
comparisons passed. Seven existing file-level capability exclusions remain
(three sqlite_scanner requirements, three require-env and one concurrentloop);
none was added for TIME.

The failures are exactly the original six records:

- `data_inlining/data_inlining_types.test:36`, `:46`, `:53`;
- `types/all_types.test:32`, `:42`, `:49`.

All fail converting native TIME at row 2, column 10 or 11. This run exits nonzero;
neither the original-query execution path nor its goldens were changed.

`dev-docs/probes/JdbcTime24PublicProbe.java` is a permanent **strict diagnostic**,
not a passing regression or a production fallback. Run it with Java 17+ and the
pinned native JDBC JAR on the classpath. Each case executes one SELECT containing
the native value and a separate native VARCHAR ground-truth column. It exits 1
on the current JAR: **six of ten public `getString` cases fail**, while finite
TIME/TIME_NS, SQL NULL and a literal VARCHAR control pass. The six cover TIME,
TIME_NS, TIMETZ, LIST, named STRUCT and positional tuple.

Published JDBC sources call `getObject` before formatting `getString`, triggering
`LocalTime`'s rejection of NanoOfDay 86400000000000. Public `getLazyString` is for
varlen storage, not a safe fixed-width TIME workaround. No qualified lossless
JDBC-cell solution was implemented; private vectors/JNI, query re-execution,
invented values, midnight wrapping and new skips remain prohibited.
[duckdb-java#448](https://github.com/duckdb/duckdb-java/issues/448) remains open.
Java Quack's supported finite-time reader qualification is independent of this
native JDBC corpus-oracle blocker; the library still explicitly rejects TIME 24:00.

Evidence: `/tmp/opencode/read11-closeout/time24/`, including the original corpus
XML/log and Java 17 public-getter output.

## November 21: row-group profile investigation

The full preceding `row_group_count.test` workload, not just the final two-file
compaction, matters. A native CLI reproduction using one thread produces one
actual row group; four threads and the unmodified default produce two. Both footer
and metadata agree, with 200 rows and SUM 19900 in each case. The smaller isolated
compaction produces one group at both thread counts.

The inspected runner references do **not** establish a mandatory one-thread
profile: `result_helper.cpp` sets hardware concurrency only for loading external
golden CSVs, `sqllogic_command.cpp` limits concurrent test loops, and
`test_config.cpp` sets one thread when explicitly given `--single-threaded`.
No replay-wide thread setting or per-test workaround was introduced. The original
`200,1` golden and its failing default-profile result remain visible as a native/
corpus physical-layout compatibility boundary, not a JVM count defect or a pass.

## November 21: independent transport and pristine reader mirrors

The independent Java Quack suite passes **95/95 on Java 17.0.19+10** and
**95/95 on Java 25.0.2+10-69**, zero failures/errors/skips. Its reading JVM contains
no native DuckDB JDBC. The qualification task now selects its actual JVM with
`-Pducklake.quack.java=17|25` (default 17), logs that runtime, records it in peer
provenance, and disables result-cache/up-to-date reuse.

The selected complete `TestUpstreamSpec11*` mirror suite runs **54 tests: 51 pass,
three fail, zero skips**. All three are the unchanged
`metadata/row_group_count.test:115` default-profile golden above, exercised by
`TestUpstreamSpec11DuckDbBackends`, `TestUpstreamSpec11ReadMetadata` and
`TestUpstreamSpec11PostgresMetadata`. They are one underlying native/corpus layout
finding across fixtures, not three independently diagnosed JVM read defects.
The MySQL pristine existing-catalog read mirrors pass. Replay Detekt passes with
the existing advisory policy.

The wide-floating cast comparison and independent mathematical midpoint witness
also pass **2/2 on actual Java 17.0.19+10**. The temporary helper first stopped
before tests on included-build configuration, then on discovery of an unrelated
Java-25-only test dependency; its final run limits discovery to the two intended
numeric methods. Neither setup failure nor stale XML is counted as a numeric pass.

The original failing runs remain alongside these scoped receipts. This is neither
a full-corpus success nor project promotion. Evidence:
`/tmp/opencode/read11-closeout/read-matrix/`.

## November 22: catalog read adaptations and guarded statistics

The first supported-reader selection executed 323 cases: 281 passed, 41 failed
because the MySQL layout guard rejected native 2.0.1 `DATETIME(6)`, and one failed
at a wide-integer floating midpoint. These were catalog compatibility findings,
not waived native failures:

- MySQL metadata admits only the qualified legacy DATETIME(0) and current
  DATETIME(6) signatures. Stored scheduling microseconds remain intact in UTC,
  including with a non-UTC JVM default and strict sub-microsecond age cutoffs.
  DATETIME(3), TIMESTAMP(6) and text masquerading as metadata clocks still reject.
- Native 2.0.1 stores the already-supported TIMESTAMP_S payload in DATETIME(6).
  The reader accepts that storage signature, validates the declared whole-second
  domain before formatting, and retains its original raw whole-second text.
  Nonzero fractions fail both raw and decoded reads; no rounding/truncation or
  admission of additional logical timestamp types is introduced.
- PostgreSQL projection now matches 2.0.1's correctly rounded wide-integer casts,
  rather than reproducing the old two-half/double-intermediate rounding. Original
  native bit comparisons remain, augmented with signed/unsigned 128-bit extrema
  and an independently expected midpoint bit pattern.

The broader follow-up selection executed **333 catalog tests: 332 passed, one
failed, zero errors/skips**. Its sole failure was the new fraction-rejection test
looking for cause text in the outer corruption exception's message. Production
correctly rejected the fraction. Only that assertion's expected outer message was
corrected; no production behavior or upstream expected value was changed to clear it.
Catalog Detekt and `checkAbi` passed (7,905 classes across 17 artifacts, all at
Java 17 bytecode or below). This invocation remains recorded as nonzero, not
retroactively called an all-green 333-test run.

The final focused rerun passes **27/27** (16 MySQL reader and 11 PostgreSQL
evolution/value cases), zero failures/errors/skips, with Detekt passing. It
qualifies the corrected fraction-rejection assertion on both raw and decoded
reads. The broader matrix was not rerun wholesale after that test-only message
correction; its original 332/333 receipt remains alongside the final 27/27.
The PostgreSQL rounding adaptation is committed as `80e7e97`.

`0a22261` adds **11 passing missing-statistics cases**, zero skips: two successive
native keyed replacements on local files, Java Quack and PostgreSQL retain exact
current live counts, conservative bounds/pruning and reader non-mutation. The
legacy local/Java/native-Quack/PostgreSQL contract also exercises native CHECKPOINT
versus explicit library ANALYZE. Missing globals never mean an empty table; no
reader attach repairs them and no 1.1 ANALYZE/write capability is enabled.

`50a5227` gates both publishers on exact-revision checks and full-corpus success.
Fourteen Python guard/graph tests, actionlint on all five changed workflows and the
actual evaluated Gradle main/SNAPSHOT preflight pass. Recovery promotion by ID is
disabled without a payload-to-verified-SHA receipt. No remote workflow, upload,
tag/push or pending-deployment action was performed. The unchanged TIME, row-group,
native interval and deferred MySQL boundaries above still prevent broad promotion.

## December 12: pristine corpus submodule updated to `1f386d51`

The `ducklake-test-corpus-replay/ducklake` submodule advanced to pristine upstream
**`1f386d5185002281360be5b51771da273a72f1d5`** (DuckLake's `v2.0` branch matching
DuckDB `v2.0.1`), and `dev-docs/probes/duckdb2-release-lock.json`'s `corpus_sha`
updated to match. No submodule contents, matchers, skips or semantic goldens were
modified.

- `metadata/row_group_count.test` (commits `313427be` and `8f6a960e`) now compares the
  compacted `compact_me` table's `row_group_count` against the actual Parquet footer
  (`getvariable('compacted_rg_count')`) rather than assuming `1`. Its pristine
  SHA-256 updates from `603a0107...` to
  `16ac5343288feaefdda17c66995d144298f2009c7c67907d6514e142c6a3e4a1`.
  `Spec11MetadataCorpusMirror` binds `added_rg_count` and `compacted_rg_count` from
  actual Parquet footers resolved through public JVM `readHierarchy().listRetainedFiles`,
  raising mirrored coverage from **6 to 7** queries on Java Quack and PostgreSQL.
- `TestReplaySetupFormat`: under DuckDB 2.0.1, `ducklake_default_version='1.0'` reopens
  existing 1.1 catalogs preserving version `1.1` and sentinel rows (while explicit
  `DUCKLAKE_VERSION '1.0'` still fails with `Cannot downgrade a DuckLake catalog`).
  In addition, 2.0.1 `postgres_scanner` (`8b9d0bbe8d`) maps DuckDB's `main` schema to
  PostgreSQL `public`; the rewrite-scope test positively verifies that `ALL_ATTACHES`
  rewrites `view/view_null_column_aliases.test` to PostgreSQL (and breaks a genuinely
  local `.db` raw-attach fixture), while `CONNECTION_ENV_ONLY` keeps hardcoded local
  fixtures off PostgreSQL.
- `TestReplayFormatRefusals`: under DuckDB 2.0.1, explicit `AUTOMATIC_MIGRATION TRUE`
  on line 37 of `partitioning/epoch_version_gate.test` migrates the 1.0 catalog to 1.1
  even with `ducklake_default_version='1.0'`, so 1.0-scoped execution passes the line 25
  expected refusal and halts earlier at line 37 (`format-out-of-scope: stored DuckLake 1.1`).
- **Remaining production follow-up:** `TestShippingCorpusCapabilities` fails on
  `add_files/add_files_json_without_extension.test` because upstream commit `3d26649b`
  switched three `add_files` tests (`add_files_json_without_extension.test`,
  `add_files_legacy_parquet_types.test`, `add_files_repeated_columns.test`) to resolve
  `parquet-testing` via `{BUILD_DIR}/../../data/parquet-testing/fixed.parquet`, and
  production `DuckDbOracle.substitute` does not substitute `{BUILD_DIR}` (the unloaded-JSON
  query also moved from line 16 to line 25).
