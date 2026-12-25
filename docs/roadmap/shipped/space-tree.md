# Space tree: profiles inside profiles

- **Status:** shipped, November 2026 (phase 17)
- **Supports:** [M1 Now](../m1-now.md), [M3 Space overview](../m3-space-overview.md),
  [M4 Privacy controls](../m4-privacy-controls.md)
- **Roadmap:** [README](../README.md)

## Goal

Group spaces like folders, and ask one question across all of them. A recall on `work` answers from
`billing-api` and `billing-web` too.

## Why

Each agent writes to the profile of its own repository, and a recall read exactly one profile. Nobody
could ask about a whole area of work.

## Owner decisions

- **Only recall reads across the tree.** [Now](now.md) joined it later. Browsing, search, export,
  forgetting and revising stay per space.
- **Writes don't change.** An agent keeps writing where it always did, and a first write still creates a
  top-level space.
- **Deleting a parent moves its children up.** Only the deleted space's own memories go.
- **Competing facts are both kept.** When two children disagree on the same key, the answer shows both,
  each with its owner.

## Decisions

- **A tree, with flat names.** One parent at most, no cycles (409), and names stay unique.
- **The tree is today's tree.** A recall about the past still uses the current one.
- **No children, no change.** Such a space runs exactly the queries and prompts it did before.
- **The parent's settings and usage counters** apply to the whole recall.

## What shipped

- **One scope per recall,** resolved once beside the time snapshot. Only the requested space's
  condition is widened, in every recall channel.
- **No crossing where it would be wrong.** Graph hops stay inside a space, message search joins on space
  and session, and a cluster is judged in the space that owns it.
- **Owner labels** in the synthesis prompt, API responses and plain-text recall, only when the scope
  holds several spaces.
- **API:** `PUT` creates a space with an optional parent, `PATCH` moves it, and stats add subtree
  totals.
- **CLI:** `profile create --parent`, `profile parent`, and a tree in `profile list`.
- **Console:** a Profiles page with drag and drop, a keyboard "Move to…" menu, and a delete dialog that
  says what will move where.

## Out of scope

- A history of the tree itself.

## Open work

- Overview and wiki across child spaces, in [M3](../m3-space-overview.md).
- Settings inherited from a parent, in [M4](../m4-privacy-controls.md), which needs it for policy.
- Name checks in the daemon, in [M0](../m0-direction-and-groundwork.md#carried-over-from-shipped-work).

## Built in

- [`profile/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/profile/),
  [`console/src/features/profiles/`](../../../console/src/features/profiles/)
