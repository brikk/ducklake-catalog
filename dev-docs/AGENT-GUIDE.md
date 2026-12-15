# Agent Guide

## Upstream watch: DuckDB JDBC end-of-day TIME

The owner parked [duckdb-java#448](https://github.com/duckdb/duckdb-java/issues/448)
as an upstream-only dependency. Its six known `24:00:00` conversion failures
are nonblocking for development, snapshots and releases. Do not request a new
waiver, propose local workarounds or repeat unchanged status to the owner.
On every upstream review follow [the watch procedure](TODO-UPSTREAM-FOLLOWUPS-2026-10-13.md#end-of-day-time-watch).
This supersedes earlier dated blocker notes.

## Verified Fixes

- After completing and fully verifying a requested fix, commit its intended changes before reporting completion.
- Include the commit SHA and verification results in the completion report.
- Do not push unless the user explicitly requests it; permission to commit is not permission to push.
- If verification is incomplete or failing, report that instead of treating the fix as complete.
- Bulk maintenance APIs must bound SQL result pages and transferred path values;
  consumers must enforce reasonable traversal budgets before destructive side effects.
   Never fetch an unbounded catalog and apply an in-memory limit afterward.

## Readability and Detekt advisories

- `MaxLineLength`, `LongMethod`, `CognitiveComplexMethod`,
  `CyclomaticComplexMethod` and `ReturnCount` are advisory warnings, not build
  gates. Their thresholds are review signals, not mandatory limits.
- Prefer readable, cohesive code over meeting these metrics. Do not wrap lines,
  split methods, add indirection or rewrite control flow solely to clear a warning.
  Extract helpers when they express meaningful responsibilities or remove duplication.
- These advisories do not require suppressions or baseline entries. Other Detekt
  rules remain enforced as configured.

## Consumer compatibility

The known catalog consumers are our own `trino-ducklake` and `doris-ducklake`
plugins (Doris is unreleased); external consumers are not known. Preserve source,
binary and JSON compatibility where practical, but do not treat it as an absolute
design constraint. A justified intentional break must be documented/versioned and
coordinated and verified with both plugins, rather than made silently. Keep existing
contract tests until a concrete contract change is recorded; never rewrite semantic
goldens to hide correctness failures. This does not relax JVM runtime floors,
NULL/BLOB/identity semantics or mixed-version write safety. See the current
[consumer policy](DUCKLAKE-1.1-CONSUMER-CONTRACT.md).

## Commit identity (Buzz agents)

When you (a Buzz agent) commit on someone's behalf, attribute the commit to the
**human who issued the request**, not to the machine's global git identity.

1. The requester is the signed author pubkey of the triggering Buzz event.
2. Look that pubkey up in [`.buzz/authors.toml`](../.buzz/authors.toml) to get the
   git `name` / `email`.
3. Commit as that identity, crediting the model as a co-author:

   ```bash
   GIT_AUTHOR_NAME="<name>" GIT_AUTHOR_EMAIL="<email>" \
   git commit -m "<subject>

   Co-Authored-By: Claude <model> <noreply@anthropic.com>"
   ```

4. **Pubkey not in `.buzz/authors.toml`?** Stop and ask — never silently fall
   back to the machine's global identity. Add the person (reviewed) first.

This matters for a **shared** Buzz agent that acts for several people. A person's
own standalone agent that only ever commits as its owner can ignore it — that
agent's global git identity is already correct.
