# Knowledge freshness

- **Status:** shipped, December 2026
- **Supports:** [M3 Space overview](../m3-space-overview.md), [developer pack](../m0-direction-and-groundwork.md),
  [context and knowledge quality](../context-and-knowledge-quality.md)
- **Roadmap:** [README](../README.md)

## Goal

Show which memories rest on something that has changed, what changed and when it was last checked, without
changing the memory.

## Why

A decision cites a method, and the method is rewritten. The decision may still be right, but nobody knows to
look. Without a link, an agent repeats it with full confidence.

## Decisions

- **A change never touches the claim.** It isn't revised, forgotten, superseded or ranked differently.
- **Only a person makes, accepts, moves or removes a link.** Pieria suggests targets from the memory's own
  citation, source item and the code its text names, and links none of them. No agent tool can review.
- **A suggestion prefers silence.** Across a space, a name that fits two files or methods suggests nothing.
- **A checkout that moved is still the same one.** A new folder continues an old one only when both have the same git
  remote and the old folder is gone. Two folders that both exist never affect each other.
- **A link belongs to one assertion revision.** A correction ends it, and the replacement doesn't inherit it.
- **State is computed when it is read,** from recorded observations. There is no queue or worker, so an old
  green badge can't survive a restart or an interrupted run.
- **Absence needs proof.** Only a scan that read files and found the path gone, an item removed from its
  source, or a complete read of a document says "missing". A skipped file, a failed run or an empty scan doesn't,
  and neither does a symbol that a syntax error may have hidden.
- **A move is a suggestion.** It is offered when the same content turns up at exactly one other scanned path.
- **The date is when the content was last confirmed,** not when the link was made or the item was listed.
- **Only hashes and names are stored,** never source text.
- **No links, no difference.** Recall and context output stay byte-identical.
- **No model sees a warning.** A synthesized answer is written without it, and the warning stands beside it.

## What shipped

| Target | What is compared |
|---|---|
| Code file | Content hash, per checkout |
| Code symbol | Signature and body; the whole file when the body has no fingerprint |
| Source item | Hash of its last fully extracted version |
| Document part | Hash of the part's text |
| Another memory | The revision that holds, and its dates |

| State | Meaning |
|---|---|
| `current` | Same as when a person last accepted it |
| `needs_review` | Changed, moved, corrected or no longer distinguishable |
| `source_missing` | Gone from its source |
| `unknown` | Not observed, unreadable in the last scan, or a past date with no observation |

- **`/freshness`** lists links to look at, newest first, without a total. `/memories/{id}/dependencies` reads
  and adds them, `/dependencies/targets` searches or suggests, and `/dependencies/{id}/review` takes
  `confirm`, `relink` or `detach`. A review names the link and target versions it was shown and gets a 409 if
  either has changed.
- **`/dependencies/suggestions`** offers links for the person's own facts, instructions and events, newest memory
  first. `POST /dependencies` accepts up to 200 and reports each as `linked`, `exists` or `stale`;
  `/dependencies/dismissals` turns them down. A linked, detached or dismissed pair isn't offered again until the
  memory is corrected.
- **Context** marks an affected claim `needs review` and adds a line saying what changed and when it was
  checked. It names up to three and counts the rest. The warning is part of the claim's price: if both don't fit, the claim is left out. An
  [unseen delivery](session-delivery.md) sends a changed warning once.
- **Recall** returns the changed links in `freshness`. The hook's text block prints the same lines as context
  under each memory, and `pieria profile recall` lists them.
- **Console:** recall results are marked, memory details have a **Depends on** section, and the overview's "Needs attention" card opens
  the review list. The same card offers **Suggested links** to accept or dismiss in bulk. Past views are read-only.

Forgetting either memory, a document or a source deletes the links to it with their history, at every cutoff.

## Limits

- **Moving a folder that has no git remote** ends the observation of its files, because nothing ties the new folder
  to the old one.
- **A folder on a disk that isn't mounted looks gone.** Scanning another clone then takes over its links.
- **Suggestions across a space cover code only.** One memory's own suggestions also cover its citation and source item.
- **`POST /code` can't report absence,** because it sends files, not a complete scan.
- **A rename with edits** shows as missing, with no suggestion.
- **A deleted file stays in the code index,** so search can still offer it. The next scan reports it missing.
- **Files indexed before this feature** are read again once by the next scan.
- The audit log keeps the recall and context responses it recorded, including a target's name. Payloads of the freshness
  and dependency routes are not stored.

## Open work

- Links in the NDJSON export and the CLI.
- Reviewing changes from sources
  ([design 07](../../superpowers/specs/2026-12-25-07-source-change-review-design.md)).

## Built in

- [`freshness/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/freshness/),
  [`domain/freshness/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/domain/freshness/),
  [`SqliteDependencyStore`](../../../modules/daemon/src/main/java/dev/alvo/pieria/storage/SqliteDependencyStore.java),
  [`console/src/features/freshness/`](../../../console/src/features/freshness/)

## Design

- [Design 04](../../superpowers/specs/2026-12-25-04-knowledge-freshness-design.md) and
  [its second version](../../superpowers/specs/2026-12-29-04a-freshness-suggestions-design.md), adopted in part
