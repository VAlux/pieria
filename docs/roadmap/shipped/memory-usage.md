# Memory usage

- **Status:** shipped, December 2026
- **Supports:** [context and knowledge quality](../context-and-knowledge-quality.md) and [privacy controls](../m4-privacy-controls.md)
- **Roadmap:** [README](../README.md)

## Goal

Show which memories agents received, opened, cited and used, without guessing any of it.

## Why

A memory that is delivered often may still help nobody. Counting deliveries alone would reward whatever is already
ranked first.

## Decisions

- **Off until a person switches it on,** per profile, with `usage.enabled` in the profile config. A sub-profile decides
  for itself. `pieria config sync` and `onboard` never change it, because their file may have come with a checkout.
- **Four signals, never inferred from each other:** `delivered` (the client confirmed the handoff), `opened`, `mentioned`
  and `applied`. The last two exist only when a client or a person says so.
- **Silence is not a "no".** A client declares which signals it reports, and a rate divides only by runs that could have
  reported. With nobody to ask, the answer is "insufficient data".
- **A score belongs to a version.** After a correction the new version starts from zero.
- **People and agents are counted apart.** Reports from the console count as a person's, everything else as an agent's.
- **No text is kept:** only ids, the signal, a UTC day, a client kind from a fixed list and a random run id made by the
  daemon. The run name a client sends stays in memory.
- **Counting can't get in the way.** One background thread writes the events. A write that fails is dropped and counted,
  and the answer, its order and its budget are the same as without counting.
- **Nothing reads these numbers but the report.** Ranking, importance and prompts don't.

## What shipped

- **`POST /context` with `usage`:** `{"run": "<random id>", "reports": ["mentioned", "applied"]}`. When the profile counts
  usage, the answer has `measured: true` and a `deliveryId`, also for `delivery: "all"`, which still repeats everything.
  Confirm or give it back through the [session delivery](session-delivery.md) routes.
- **`POST /usage/events`** reports up to 50 pieces by receipt and handle. A signal that is unknown or was not declared
  answers 400. A receipt or handle that is unknown, unconfirmed, older than 24 hours, someone else's or from a profile
  that doesn't count answers 404. Nothing of a refused batch is stored.
- **`GET /usage?days=7`** (1 to 30) returns totals, the same by delivery day and client, and the 100 most used versions.
  **`DELETE /usage`** clears the data and keeps the setting.
- **Opening** counts for the run that received the handle. Without a confirmed delivery it is an inspection, outside
  every rate, as is reading a memory in the console (once per memory and day).
- **Deletion:** events leave after 30 days. Switching off deletes them and every receipt at once, and forgetting a memory
  deletes its own.
- **Clients:** `pieria context --usage` prints a receipt, `pieria usage report` sends signals and `pieria usage` shows the
  numbers. The console confirms what Recall shows in Context mode, offers "I used this" on each piece, and has a Usage page.

## Differences from the design

- No idempotency key: an event is unique by run, version, signal and actor, so repeating a report changes nothing.
- `delivery: "unseen"` answers are counted in a profile that counts, even if the client didn't ask, because they are
  confirmed anyway. Without `usage` they stay outside the reporting rates.

## Limits

- **MCP agents don't take part.** The MCP server can't confirm that an answer reached the model, so only their openings
  count, as inspections.
- Who is asking comes from request headers, as everywhere on this local API. An honest client is assumed.
- Receipts and runs are in memory. After a restart, earlier answers can't be reported on any more.
- The number of lost events starts from zero with the daemon.
- A successful outcome is never checked, so "used" doesn't mean "right".

## Open work

- An experiment that lets usage influence ranking. It needs real data first and a comparison with the
  [context quality suite](context-evaluation.md).

## Built in

- [`UsageService`](../../../modules/daemon/src/main/java/dev/alvo/pieria/usage/UsageService.java),
  [`SqliteUsageStore`](../../../modules/daemon/src/main/java/dev/alvo/pieria/storage/SqliteUsageStore.java),
  [`UsageController`](../../../modules/daemon/src/main/java/dev/alvo/pieria/api/controller/UsageController.java)
- Migration `V28__memory_usage.sql`
- [`UsagePage.tsx`](../../../console/src/features/usage/UsagePage.tsx)

## Sources

- [Design 08](../../superpowers/specs/2026-12-25-08-memory-usage-design.md)
