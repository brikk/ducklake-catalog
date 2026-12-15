# Triaged work queue

Remaining work after current-code triage and the verified
[priority](archive/FIX-PRIORITY-FINDINGS-2026-10-28.md) and
[harness integrity](archive/FIX-HARNESS-INTEGRITY-2026-10-28.md) repairs. The
[74-item triage report](archive/TRIAGE-2026-10-28.md) preserves the original evidence
against `662a84a`; completed repairs are not repeated in this queue.
There are **16 open findings**: **0 unfixed reproduced defects** and **16 implemented
repairs pending qualification**, plus **3 delivery controls now implemented and
locally validated, pending remote workflow confirmation**.
Missing features or missing evidence are not counted as reproduced bugs.

**Namespace:** `review R04` below is a September residual ID, not
the similarly numbered 1.1 read requirement. No sibling implementation is assigned
or edited by this queue.

## Unfixed confirmed defects

None remain in this triaged implementation queue. The repairs below have passing
scoped regressions, not a fully green project gate. External/native failures,
delivery controls and separate feature/maintenance work remain open; this is not a
claim that the whole system is bug-free.

The intermittent Quack `Current transaction is aborted` failures recorded below
(H14, JDBC2.0.0.1, H11, N13) are [diagnosed](archive/QUACK-TRANSACTION-DIAGNOSIS-2026-11-03.md)
as a driver early-close / native interrupt race, not catalog behavior. The driver
fix is adopted as [quack-jdbc 0.12.1](archive/UPGRADE-QUACK-JDBC-0.12.1-2026-11-03.md)
with a deterministic regression; the original failures stay recorded as history.

## Historical qualification evidence for implemented repairs

The status descriptions below record the original runs. As of December 15,
the known end-of-day JDBC cases are an [upstream watch](TODO-UPSTREAM-FOLLOWUPS-2026-10-13.md#end-of-day-time-watch),
not a reason to reopen these repairs, halt qualification, or request approval.

The [H05 → H09 → H08 implementations](archive/FIX-HARNESS-STAGES-2026-10-29.md)
and [review R04 setup repair](archive/FIX-REVIEW-R04-READ-SESSION-2026-10-29.md)
pass their scoped regressions. H09 exposes six original
all-types corpus queries whose native TIME24:00 values the pinned JDBC driver cannot
represent. Keep those failures visible without new skips or fabricated values.
The [N13 required-message guard](archive/FIX-N13-COMMIT-MESSAGE-2026-10-30.md)
also passes its scoped regressions and returns to the same strict baseline on a
second full run; its first full run's intermittent evolution failure is preserved
in the evidence, not silently discarded.
The [N05 expiry selector repair](archive/FIX-N05-EXPIRY-CRITERIA-2026-10-30.md)
also passes all scoped checks with the same strict full-project blocker.
The [H07 attachment-state repair](archive/FIX-H07-ATTACHMENT-STATE-2026-10-31.md)
passes its transition/coverage/setup regressions, also pending strict qualification.
The [N03 nested-type repair](archive/FIX-N03-NESTED-TYPES-2026-11-01.md) passes
its library regressions and Java17/25 API checks. Its corrected grammar requires
[coordinated Trino/Doris adoption](HANDOFF-N03-NESTED-TYPES-2026-11-01.md), not a
silent consumer cutover or a claim that those plugins were verified here.
The [H15 formatter repair](archive/FIX-H15-FLOAT-TEXT-2026-11-01.md) ports the
pinned native Grisu/FPP behavior, with Java17–25 and strict native raw-bit evidence;
its full run also retains only the parked strict baseline.
The [N19 typed Boolean hash repair](archive/FIX-N19-BOOLEAN-HASHES-2026-11-01.md)
passes its hash/label/sort/type-provenance checks on Java17/25, with raw/live row
representations unchanged and the same full-project qualification boundary.
The [H14 single-execution repair](archive/FIX-H14-DML-RETURNING-2026-11-01.md)
passes all13 new regressions and the eight existing integrity controls on Java17/25.
Full replay198/199 retains the same strict TIME baseline. Its full run and an
unchanged Quack-only repeat additionally expose aborted-transaction failures in
different direct-Java tests; those failures remain open, not waived as baseline.
The [H06 resource-budget repair](archive/FIX-H06-RESOURCE-BUDGETS-2026-11-01.md)
passes all38 new regressions within117 focused checks on each of Java17/25,
including isolated32MiB/256KiB heap/stack witnesses. Bounded reading/parsing now
share the replay watchdog; public ASTs, loop products and substitution are bounded
without truncation. The latest full run passes1,177 catalog,91 direct-Java Quack
and80 SLT tests; replay207/208 retains exactly the six parked TIME failures, with
the original corpus totals/exclusions unchanged. The later Quack pass is retained
alongside, not substituted for or claimed as a fix to, the earlier failures.
The [JDBC2.0.0.1 adoption](archive/UPGRADE-DUCKDB-JDBC-2.0.0.1-2026-11-02.md)
fixes the tuple-list native getter crash reported in our upstream#728 comments,
with positional tuple/native-text compatibility preserved. All20 new regressions
pass within191 focused checks on Java17/25. Latest forced full:1,177 catalog,
91 direct-Java Quack and80 SLT pass; replay227/228 retains exactly the six strict
TIME records, with corpus totals/exclusions unchanged. Two earlier Quack-backed
evolution failures, their unchanged eight-case passing repeat and the later
baseline-only full run remain recorded; their cause is not claimed fixed.
The [H11 conditional-policy repair](archive/FIX-H11-CONDITIONAL-POLICY-2026-11-02.md)
applies skip/only policy per term in both expansion and replay while preserving
the existing positive predicate API. All22 new regressions pass within200 focused
checks on Java17/25; full SLT94/94 and replay235/236 retain only the parked TIME
records in the affected modules. The full run's additional Quack abort remains
preserved alongside an unchanged91/91 Quack repeat, not diagnosed as repaired.
The [H12 loop-termination repair](archive/FIX-H12-LOOP-TERMINATION-2026-11-02.md)
rejects EOF in open loop/foreach scopes and does not treat data or skipped
endloop text as a closing directive. All32 new regressions pass within232 focused
checks on Java17/25; the948-file census has zero new closure refusals. Full1,177
catalog,91 direct-Java Quack and118 SLT pass; replay243/244 retains only the six
parked TIME records, with original corpus totals/exclusions unchanged.
The [H13 loop-frame repair](archive/FIX-H13-LOOP-SHADOWING-2026-11-02.md) preserves
ordered replacement frames, including repeated names and newly introduced
placeholders, while guards still resolve the innermost raw iterator. All26 new
regressions pass within258 focused checks on Java17/25. Full1,177 catalog,
91 direct-Java Quack and133 SLT pass; replay254/255 retains only the six parked
TIME records, with original corpus totals/exclusions unchanged.
The [H16 golden-keyword repair](archive/FIX-H16-GOLDEN-KEYWORDS-2026-11-02.md)
retains raw expected cells and lazily accepts exact keyword-expanded alternatives,
without creating regex/hash/coercion/layout controls from expanded text. All37 new
regressions pass within331 focused checks on Java17/25. Full1,177 catalog,
91 direct-Java Quack and133 SLT pass; replay291/292 retains only the six parked
TIME records, with original corpus totals/exclusions unchanged.

| ID | Priority | Pending boundary |
|---|---|---|
| H05 | P1 | Measured oracle/mirror counts, skip reasons and positive coverage guard implemented; shared batch qualification remains blocked. |
| H09 | P2 | Conversion sentinels removed; six TIME24:00 corpus failures now remain visible. Needs separately scoped lossless support and a passing qualification rerun. |
| H08 | P2 | Oracle SQL expectations separated from adapter setup errors; shared batch qualification remains blocked. |
| review R04 | P2 | Required PostgreSQL/MySQL read-session setup now fails closed regardless of format opt-in; all catalog regressions pass, but the project TIME24:00 qualification gate remains blocked. |
| N13 | P2 | Required-message snapshot writes now refuse before mutation on every attempt; all 22 regressions and 1,140 catalog tests pass. Strict project qualification remains blocked. |
| N05 | P2 | Conflicting expiry criteria now reject; DuckDB timestamp selection uses the existing UTC-safe rendering. All 19 regressions and 1,159 catalog tests pass; strict project qualification remains blocked. |
| H07 | P2 | Attachment state now follows successful SQL, with persistent multi-lake/pinned gates and quoted DETACH support. All 16 transition regressions pass; full replay is 161/162, blocked only by the strict TIME records. |
| N03 | P2 | Unsafe nested field names now quote unambiguously; the shared parser preserves names/case. All 18 new regressions and 1,177 catalog tests pass. Consumer adoption and strict project qualification remain pending. |
| H15 | P2 | Pinned native floating text is now JVM-independent, including FLOAT fallback and signed NaN. Both JVMs pass36 focused tests and100K paired native samples; full replay167/168 retains the parked strict baseline. |
| N19 | P2 | Scalar Boolean hashes now use retained SQL metadata and native1/0 before sorting; VARCHAR/nested/raw rows and the untyped descriptor remain unchanged. All18 new tests pass; full replay185/186 retains the parked strict baseline. |
| H14 | P2 | DML query records now consume typed rows or large changed-row counts from one standard JDBC execution. All13 regressions pass on Java17/25; full replay198/199 retains the parked strict baseline. Project qualification also records the separate Quack transaction failures above. |
| H06 | P2 | Parsing/allocation/nesting/expansion budgets and the preparation watchdog are implemented; all38 new regressions pass on Java17/25. Full replay207/208 retains only the six parked TIME records, with no added exclusions or resource refusals. Strict project qualification remains pending. |
| H11 | P2 | Conditional policy now matches upstream per term, without hiding syntax errors or consulting unreachable bindings. All22 regressions pass on Java17/25; full affected-module checks retain only the six strict TIME records. Shared qualification remains pending; original Quack failure and passing repeat are preserved above. |
| H12 | P2 | Unclosed loop/foreach bodies now become explicit malformed records instead of runnable loops; real terminators retain nesting/provenance. All32 regressions pass on Java17/25; full replay243/244 retains only the six parked TIME records. Strict project qualification remains pending. |
| H13 | P2 | Loop text/file paths now consume ordered frames without collapsing duplicate names; guards retain native innermost lookup. All26 regressions pass on Java17/25; full replay254/255 retains only the six parked TIME records. Strict project qualification remains pending. |
| H16 | P2 | Golden cells retain raw text with lazy exact keyword alternatives; raw controls/coercions and structural boundaries remain authoritative. All37 regressions pass on Java17/25; full replay291/292 retains only the six parked TIME records. Strict project qualification remains pending. |

## Confirmed delivery-control gaps

The original configuration/task-graph defects were not proof that a published
artifact was broken. The November 21 implementation now gates both publishers on
exact-revision verification, checks evaluated versions/tags and isolates exhaustive
CI concurrency. Python unit/graph tests, actual Gradle preflight and actionlint pass;
no workflow was dispatched or artifact published locally. Confirm operational
behavior on the next authorized run; see [release controls](RELEASING.md).

| ID | Missing control |
|---|---|
| B02 | Implemented: reusable required checks and full corpus emit the SHA only on success; publishers need that result and recheck the exact checkout. |
| B03 | Implemented: evaluated root/module/Maven versions agree; channel/tag and tag commit are checked again before upload. |
| B04 | Implemented: event/full-corpus-aware concurrency isolates exhaustive runs; publication uploads are not cancelled mid-run. |

## Separate capability and qualification work

- **Known external failures:** keep the exact native gates and original failures in
  the [upstream TODO](TODO-UPSTREAM-FOLLOWUPS-2026-10-13.md) and
  [checkpoint](R07-SCOPE-AND-QUALITY-CHECKPOINT.md). They were not rerun or waived here.
- **Consumer adoption / evidence:** qualify newer exact catalog artifacts and
  affected engine behavior; missing fleet/cancellation/CDC evidence is not a proved
  connector bug. Current Trino 483/484 and Doris API24 released-lane checks do not
  promote the separate R07 candidate lane.
  When adopting the new replay artifact, both general connector conformance suites
  must enforce a meaningful positive `requireMirrorPasses` threshold; legacy
  record/oracle totals are not verified engine coverage. No sibling edit or rerun
  is assigned by this library repair batch.
- **Bounded maintenance:** source audit confirms both orphan listings and Doris
  queued cleanup remain unbounded. This is a real scalability/safety hardening gap,
  not a measured OOM or deletion-loss incident. Preserve root/table namespaces,
  SQL/path/aggregate traversal budgets, and all young/undated queued ownership;
  age-filtered candidate batches are not a complete orphan known set. See
  [contract limits](../docs/FILE-REFERENCE-NAMESPACES.md).
- **Deferred features / contracts:** current-default metadata, full encryption,
  broader authoring/evolution, unknown-writer policy, failed-DROP retry inventory,
  physical leases and full MySQL inline preparation/publication need their own
  scope decisions. Keep the existing refusals and retention boundaries until qualified.
  W01–W06 and native M01 remain in the [1.1 TODO](TODO-DUCKLAKE-1.1-SUPPORT.md).
- **Optional hardening:** broader API/release-aware JVM checks, structural/lint
  hygiene, reproducible inputs, dependency automation, permission declarations,
  schema freshness and future toolchain/native-access work are inventoried in the
  report, not silently counted as current runtime failures or automatic assignments.
