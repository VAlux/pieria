# Incremental context delivery

Design 03 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

**Implemented** on 2026-12-26 in [Session delivery](../../roadmap/shipped/session-delivery.md). MCP stays
stateless, which this design allows; [03a](2026-12-26-03a-mcp-session-delivery-design.md) proposes a way to change that. References to later designs describe extension points for those phases.

Depends on [01](2026-12-25-01-context-budget-design.md) and [02](2026-12-25-02-unresolved-conflicts-design.md). Applies to context delivery only.

## User outcome

An agent asks about curation, then about the outline in the same session. The second answer can
spend its budget on new details. A newly disputed curation rule must reappear immediately.
After compaction the agent can recover the full context again.

## Interface

Without a delivery option `POST /context` keeps no session history. Accept `delivery: "all" | "unseen"`
(default `all`). For `unseen` require a nonblank `sessionId` and a client-generated `generation`
identifying this context window. The gateway adds a stable client identity and, where known,
a worktree identifier derived locally. Never reuse the ingest session as implicit delivery consent.
A client lacking a stable scope must use `all`. Explicit recall and expansion always work.

```json
{
  "query": "How does the outline change?",
  "sessionId": "session-42",
  "generation": "window-2",
  "delivery": "unseen",
  "tokenBudget": 1500
}
```

The daemon returns the [01](2026-12-25-01-context-budget-design.md) response plus an opaque `deliveryId` for a nonempty reservation.
The transport calls `POST /context/deliveries/{id}/ack` after successfully handing the text to
the client. `DELETE /context/deliveries/{id}` releases a failed attempt. Bind both operations to
the requesting profile, client and window. Both are idempotent. Acknowledgement means handoff,
never proof the model read or applied the text. For an MCP adapter without a post-write callback,
carry the receipt into the next request through the host or stay stateless. Never mark a delivery
on tool invocation alone.

## Identity and lifecycle

- Partition state by requesting profile ID, client, worktree, session, subagent and generation.
  Use separate partitions for different normalized source filters, subtree membership and explicit
  time arguments. Default “now” advances within the same partition. Do not key by wall clock,
  query or transaction watermark, which would defeat reuse.
- Within a partition, identify each unit by owner, memory, selected revision set, section identity
  and a digest of its displayed meaning. Include validity, attribution, citations, conflict versions
  and [freshness](2026-12-25-04-knowledge-freshness-design.md) state. Exclude position, handles, elapsed times and surrounding formatting.
  Reoffer changed units and units with a newly added or removed warning. A partial delivery covers
  only those units actually rendered. Omission lists and counterpart references do not count.
- A compaction or reset rotates the generation before the next request. Late acknowledgements
  cannot affect the new generation. A fresh session, worktree or subagent starts empty.
  `DELETE /context/sessions/{sessionId}` clears the caller's delivery state in this profile.

## Concurrency and failure

Use a bounded in-memory daemon cache with no durable writes. Expire idle partitions after 24 hours.
Cap at 1,000 partitions and 2,000 acknowledged units each. Evict least recently used entries.
Restart, eviction or disabled tracking may repeat evidence. They must never hide unseen evidence.

1. Retrieve and qualify candidates at a single snapshot. Remove acknowledged optional units
   before packing. Keep any user-required units. Rebuild notices for the remaining pieces.
2. Under a short per-partition lock, check for competing reservations, repack if needed and claim
   only units in the final text for 30 seconds. No model, storage or transport call holds this lock.
3. If nothing remains, report `all_seen`, `pending_delivery` or `no_match` in structured metadata.
   For pending units provide a retry delay. Never treat them as acknowledged.
4. Commit claims on acknowledgement. On timeout, cancellation or failure release them. Treat an
   expired receipt as a no-op. A lost acknowledgement may repeat text. An old receipt can never
   acknowledge replacement content. Purge affected references on forget and profile deletion.

## Acceptance

- Two overlapping queries fill freed space with the next eligible item. Broader budgets can still
  fetch previously omitted paragraphs. Explicit `memory_get` works for a seen paragraph.
- Two simultaneous callers cannot both reserve one unit in a healthy partition. Simulate disconnect,
  timeout, retry, delayed acknowledgement and restart with a controllable clock.
- Changing a conflict or citation repeats only affected units. Verify historical queries, filters,
  worktrees, subagents and compaction boundaries. No hidden content appears in delivery metadata.
- [05](2026-12-25-05-context-evaluation-design.md) measures repeat cost separately from retained fact coverage. [08](2026-12-25-08-memory-usage-design.md) may observe
  successful acknowledgements only when usage measurement has been enabled.
