# Session delivery

- **Status:** shipped, December 2026
- **Supports:** [M7 Pieria agents](../m7-pieria-agents.md),
  [context and knowledge quality](../context-and-knowledge-quality.md)
- **Roadmap:** [README](../README.md)

## Goal

Let an agent that asks for [budgeted context](recall-quality.md) twice spend the second budget on
evidence it doesn't have yet.

## Why

Two related questions find much of the same evidence. Sending it again costs tokens and pushes out the
details that would have been new.

## Decisions

- **Repeat rather than hide.** Evidence is left out only after a client confirmed it was handed over, or
  for the 30 seconds in which another request is handing it over. A restart, an eviction or a lost
  confirmation repeats text.
- **Off unless asked.** Without `delivery: "unseen"` a request keeps and reads no history. Expanding a
  handle always works and never counts as delivery.
- **The caller names its context window.** The daemon can't see a compaction, so the caller sends a
  `generation` and changes it whenever the window loses text.
- **Acknowledged means handed over.** It never means that a model read or used the text.
- **The last state seen is what counts.** A claim comes back when its validity, source, citation or
  [conflict notice](unresolved-conflicts.md) changes, and again when the change is undone.
- **Memory only.** Nothing is written to disk, exported or shown to a model.

## What shipped

- **`POST /context`** takes `delivery` (`all` by default, or `unseen`), `sessionId`, `generation`, and
  optionally `worktree` and `subagent`. `unseen` without a session and a generation is a 400.
- **The answer** has a `deliveryId` when its text holds claims. When there is nothing to offer it has a
  `deliveryStatus` instead:

  | `deliveryStatus` | Meaning |
  |---|---|
  | `all_seen` | Everything found was already delivered to this window |
  | `pending_delivery` | Another request holds the rest; try again after `retryAfterSeconds` |
  | `no_match` | Nothing was found |

  An answer with omissions but neither field has evidence left that doesn't fit the budget.
- **`POST /context/deliveries/{id}/ack`** confirms the handoff and **`DELETE /context/deliveries/{id}`**
  gives the claims back. **`DELETE /context/sessions/{sessionId}`** clears the session. All three answer
  204 whether or not anything matched, so a receipt reveals nothing about another caller.
- **What counts as one window:** profile, client and harness (from the `X-Pieria-*` headers), worktree,
  session, subagent, generation, source filter, the set of profiles read, and any explicit time. The
  default "now" moves on inside one window.
- **Looking further.** Evidence is left out after ranking, so each search channel returns as many extra
  candidates as the window holds memories (`channel-limit` plus that number, up to 100). A window without
  history reads exactly like a complete answer. Later answers fill the budget with new, weaker matches: a
  caller who wants short answers sets a small budget
  ([measurement](../../superpowers/specs/2026-12-26-03a-mcp-session-delivery-design.md#after-the-ranking-fix)).
- **Concurrency.** Packing runs unlocked and is repeated under the window's own lock only when another
  request got in between, so two requests never claim the same piece.
- **Limits:** 1,000 windows, 2,000 pieces each, least recently used out first; a window idle for 24 hours is
  dropped. Forgetting a memory or deleting a space removes its references at once.
- **CLI:** `pieria context --delivery unseen --session … --generation … [--subagent …]` confirms after the
  text is printed and gives the claims back when printing fails. It derives an opaque worktree id from the
  project directory. Why an answer is empty goes to standard error.

## Limits

- **MCP `context` always sends everything.** The MCP server isn't told when the client's window is
  compacted, and a tool result has no confirmation. Guessing either could hide evidence from an agent that
  lost it.
- A passage repeated word for word in one memory counts as one piece.
- **Looking further has an end.** A search channel never returns more than 100 candidates, so a window that
  already holds about 90 matches of one query can be told `all_seen` while weaker matches remain.

## Open work

- Unseen delivery for the MCP tool, with Claude Code's hooks naming the window and confirming the handoff
  ([design 03a](../../superpowers/specs/2026-12-26-03a-mcp-session-delivery-design.md), on hold).
- Pushing context as files come into scope
  ([design 09](../../superpowers/specs/2026-12-25-09-file-context-design.md)).
- Freshness warnings as part of a claim's state
  ([design 04](../../superpowers/specs/2026-12-25-04-knowledge-freshness-design.md)).
- Measuring repeat cost ([design 05](../../superpowers/specs/2026-12-25-05-context-evaluation-design.md)).

## Built in

- [`ContextDeliveries`](../../../modules/daemon/src/main/java/dev/alvo/pieria/retrieval/ContextDeliveries.java),
  [`ContextCommand`](../../../modules/cli/src/main/java/dev/alvo/pieria/cli/command/context/ContextCommand.java)

## Design

- [Design 03](../../superpowers/specs/2026-12-25-03-session-delivery-design.md)
