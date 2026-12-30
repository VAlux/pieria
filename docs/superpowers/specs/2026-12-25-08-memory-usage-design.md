# Memory usage and effectiveness

Design proposal 08 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

Uses [01](2026-12-25-01-context-budget-design.md), [03](2026-12-25-03-session-delivery-design.md) and [05](2026-12-25-05-context-evaluation-design.md). Complements [privacy controls](../../roadmap/m4-privacy-controls.md).

> **Implemented** on 2026-12-30; [memory usage](../../roadmap/shipped/memory-usage.md) describes the result and where it differs.

## User outcome

A person wants to know which memories agents actually used. A maintainer wants to know if a
higher delivery rate helped anyone. Report observable actions separately and name the evidence
behind every metric. Reading a record does not establish that its advice was correct.

## Collection contract

Collection is off by default for each profile. Only the person can change the setting in the
console or profile configuration. The daemon remains the only writer. No remote analytics,
transcript mining, model calls, raw query logs or automatic ranking changes. [03](2026-12-25-03-session-delivery-design.md) still
works with measurement disabled.

| Signal | Allowed producer | Meaning |
|---|---|---|
| `delivered` | Daemon after confirmed transport handoff | This revision reached the client |
| `opened` | Successful explicit expansion or detail view | The recipient requested more detail |
| `mentioned` | Client reporting a structured citation to a delivered record | The record was referenced |
| `applied` | Person or participating agent making an explicit report | The recipient says the record informed an action |

Track actor class separately. Do not infer “applied” from a tool invocation, generated wiki citation,
successful test or screen impression. Uninstrumented clients contribute no inferred negatives.
Exclude automated indexing, Sleep, prefetch and synthetic evaluation.

## Events and privacy

- When enabled, issue an opaque receipt tied to a successful delivery, authorized owner,
  participating client, random run ID and exact revision set. The ordinary `delivery: "all"`
  path can request a receipt and acknowledge handoff without suppressing later results.
  Only confirmed handoffs enter denominators. Expire reporting receipts after 24 hours.
- `POST /usage/events` accepts a receipt, piece handle, `mentioned` or `applied`, and an
  idempotency key. Return 204 on acceptance or duplicate. Reject unknown signals with 400 and
  inaccessible or expired references with 404. A recipient cannot report a different revision,
  impersonate a human action or set a delivery count. Limit batches to 50 events.
- Persist one event per owner, random run, revision, signal and actor class, with UTC day, client
  category and full/partial coverage. Merge partial to full within a run. Store no user text,
  prompts, paths, commands, contact identifiers or stable device identifiers. Drop failed writes
  with a diagnostic counter. Usage must never block delivery or fail a recall.
- For subtree reads require opt-in at both requester and owner. Attribute each event to its owner
  and keep reporting profile-local. Respect source visibility. Forgetting deletes linked events
  and invalidates receipts. Purge events older than 30 days daily and apply the cutoff on reads.
  Turning off collection immediately stops writes, clears receipts and purges saved events.
  Provide `DELETE /usage` to clear data without changing the setting.

## Reporting

`GET /usage?days=7` accepts 1–30 days. Return observation start, client coverage, dropped-event
count and totals per signal. Group by the delivery day and producing client for cohort metrics.
Count unique run-revision pairs. Include only recipients that support the relevant follow-up
signal. Report an open without prior tracked delivery as a standalone inspection, outside rates.

For example, ten runs received version A, six had reporting support, two of those reported use.
Show “2 of 6 reporting runs applied this version, 4 runs unmeasured.” Do not assign the score to
version B after an edit. Empty cohorts show “insufficient data”. Display human and agent reports
separately. The console explains that reports are voluntary and a successful outcome is unverified.

## Future ranking experiment

Only after an independent review of [05](2026-12-25-05-context-evaluation-design.md) results, try a replay-only tie-break between equally
relevant candidates. Compare a smoothed applied rate `(applied + 1) / (eligible deliveries + 2)`
with the existing order. Preserve room for underexposed records. Never demote required evidence,
warnings or a stronger match. Report exposure concentration, cold-start coverage and qualified
recall. Production ordering, Now importance and urgency stay unchanged in this release.

## Acceptance

- Disabled collection creates no events or receipts for analytics. Confirm independent session
  suppression, mixed-consent profiles, deduplication, unsupported clients and receipt expiry.
- Verify the worked cohort, a zero denominator, a new revision, a partial expansion and late signals.
  Expiring, clearing or forgetting data immediately changes the report and leaves no text behind.
- Inject storage failure. Delivered context, scores, timing semantics and error handling stay intact.
  Verify exports, ordinary logs and model prompts contain no measurement data.
