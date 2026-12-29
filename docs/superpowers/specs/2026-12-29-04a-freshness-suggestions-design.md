# Knowledge freshness: the second design

Alternative to [design 04](2026-12-25-04-knowledge-freshness-design.md) · approved 2026-12-29 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

> **Partly adopted.** Design 04 was built twice at the same time. The version of 2026-12-28 is the one in the code, and
> these parts of this design were added to it: suggestions across a space with bulk accept and dismiss, `unknown` for a
> symbol that a syntax error may have hidden, warnings in recall, and a checkout that keeps its links when its folder
> moves. Schema, class names and routes below are otherwise not what was built.
> [Knowledge freshness](../../roadmap/shipped/knowledge-freshness.md) describes the result.

Builds on [code indexing](../../roadmap/shipped/developer-features.md), [temporal truth](../../roadmap/shipped/bi-temporal-truth.md),
[unresolved conflicts](../../roadmap/shipped/unresolved-conflicts.md) and [session delivery](../../roadmap/shipped/session-delivery.md).

## Intent

A decision cites a method that moved. A conclusion rests on a memory that has since been corrected. A person can see
which dependency changed, when it was last checked, and whether the decision needs another look. An agent that receives
the decision gets the same warning. The decision may still be true, so nothing here changes it.

**Goals:** links that a person confirmed, a state that is never falsely green, and one place to review what changed.

**Non-goals:** a file watcher, automatic re-indexing, transitive dependencies, model-proposed links, and changes to
cluster or wiki invalidation.

**This would be a failure if** it revised, hid or re-ranked a memory, flagged something nobody confirmed, or reported a
file as gone because a scan was incomplete.

## Approaches

| Where links come from | Trade-off |
|---|---|
| By hand only | Precise, but most decisions would never have a link |
| **Suggested by Java, confirmed by a person** (chosen by the owner, 2026-12-29) | Good coverage for little effort; needs bulk accept |
| Created automatically on a unique match | No effort, but a passing mention becomes a dependency |

| How state is kept | Trade-off |
|---|---|
| Durable work items and a worker that recomputes edges (the first draft) | Needs a "pending" state so that reads aren't stale |
| **Compare at read time** (proposed) | Observations are written with the index update and state is a join, so there is no worker, queue or pending state |

## What can be linked

A link goes from one **assertion revision** to one target in the same profile. A correction ends the link, as it does for a
conflict. The replacement gets fresh suggestions.

| Target | Locator | Fingerprint |
|---|---|---|
| Code file | Repository, relative path | Indexed content hash |
| Code symbol | Repository, path, kind, qualified name, signature | Hash of the symbol's own text, else the file's hash |
| Supporting memory | Assertion ID | Selected revision ID and its validity bounds |

**Harvest items and document parts are not separate targets,** unlike in the first draft. A changed harvest item already
retires the memories it no longer supports, and a stored document's original never changes. A link to the supporting
memory covers both, and stays quiet when an edit to the item left that statement alone.

Suggestions cover code only. A person adds a link to a supporting memory from the memory's details.

## Suggestions

Suggestions are computed on request and never stored. Only a dismissal is stored, per revision and target.

- **Which memories:** current facts, instructions and events of the person's own. Memories with an outside origin, and trace,
  task, code-index, code-summary and cluster memories, are left out.
- **What matches:** a path, or the end of one at a `/` boundary, that fits exactly one indexed file (so a unique bare file
  name counts); or a full qualified name that fits exactly one symbol. A bare class or method name never matches.
- **If a symbol and its file both match,** only the symbol is offered.
- Matching reads the memory's text as data. No model is involved.

Accepting takes the target's **current** fingerprint as the baseline. It means "this holds against the code as indexed
now", not "as it was when the memory was written", and the console says so next to the button.

## Observing code

- **Symbol fingerprint.** `CodeIndexingService` hashes the lines from the symbol's start to its end with common indentation
  removed, and stores the hash on `code_symbols`. This works for every language pack. A class covers its members.
- **Same transaction.** `indexOne` appends an observation for each linked target in the file when its fingerprint or
  presence differs from the last. If nothing differs, only the target's last-checked time moves. This also runs for files
  that indexing skips as unchanged. Unlinked code costs one indexed lookup per file.
- **A symbol** whose signature changed is found by its qualified name. Exactly one match means changed. Several mean ambiguous.
  None in a successfully parsed file means it is missing from that file. A failed parse observes nothing.
- **Scan manifest.** `CodeDiscovery` reports every candidate path it saw, including those it couldn't read, and whether the
  listing succeeded. Only a successful, non-empty listing of a whole directory can mark a linked file missing. A seen but
  unread file becomes `unknown`. A direct `POST /code` batch can report changes, never absence.
- **Repository identity.** The normalized git remote plus the scanned subdirectory, else the canonical root path, stored on
  `code_files`. A scan speaks only for its own repository. If another repository in the space takes over the same path, the
  link becomes `unknown`.
- **Moves.** If a missing file's hash equals that of exactly one file in the same scan, the review offers that path. The link never
  moves by itself.

Freshness is only as recent as the last `pieria onboard --source-code`. Files indexed before this release have no symbol
fingerprints until `--reindex`; until then their links compare the whole file and say so.

## States

| State | When | Actions |
|---|---|---|
| `current` | The latest observation matches the accepted fingerprint | — |
| `needs_review` | The target changed or became ambiguous, or the supporting memory was corrected, replaced or ended | Confirm, relink, detach |
| `source_missing` | A complete scan or a parsed file confirmed absence | Relink, detach |
| `unknown` | No usable observation | Re-index |

A memory shows its most serious state, in the order missing, needs review, unknown, current. No links means no badge. The
last-checked date is always shown. A later matching observation restores `current`.

## Data

- `dependency_targets`: profile, kind, locator, last-checked time. Unique per locator, indexed by path.
- `dependency_observations`: append-only, with presence and fingerprint, on the temporal transaction sequence.
- `dependencies`: the revision and target, unique as a pair.
- `dependency_versions`: append-only `accept`, `confirm`, `relink` and `detach`, each with its accepted fingerprint and granularity.
- `dependency_dismissals`.

Supporting memories have no observations: their state is read from the validity segments. Only hashes and identifiers are
stored, never source text. All SQL lives in one `SqliteDependencyStore`, called from `MemoryStore`, like `SqliteDisputeStore`.

## API

Relative to `/v1/profiles/{name}`. A person's actions only: no agent tool can link or review.

| Method | Path | Purpose |
|---|---|---|
| GET | `/dependencies/suggestions` | Suggested links, newest memory first, optionally for one memory; cursor |
| POST | `/dependencies` | Accept up to 200 links; each names its revision, target and the fingerprint shown |
| POST | `/dependencies/dismissals` | Dismiss up to 200 suggestions |
| GET | `/memories/{id}/dependencies` | One memory's links with state, reason and last check |
| GET | `/freshness?state=` | Affected memories, `needs_review` by default; cursor, never a total |
| POST | `/dependencies/{id}/review` | `confirm`, `relink` or `detach`, with the expected version and fingerprint |

A bulk accept reports each item as `linked`, `exists` or `stale`, and one stale item doesn't fail the others. A review
against an outdated version or fingerprint is a 409.

## Where it shows

- **Recall and context** warn for `needs_review` and `source_missing` only, and the hook and CLI text print the warning. In
  context the warning is part of the claim's price: if both don't fit, the claim is left out.
- **Session delivery:** the state, link version and observed fingerprint join the claim's digest, so a changed warning is
  delivered once. The last-checked time doesn't join it, or every re-index would repeat everything.
- **Console:** a badge and link list in memory details, and an overview card that opens two lists: what needs review, and
  suggestions with select-all for the loaded page. It reuses the conflict feature's drawer pattern.
- **Unchanged:** ranking, model prompts, clusters, the wiki and Now. With no links, every response is byte-identical.

## Visibility

- Both ends must pass the read's temporal rule and source filter. Otherwise the link doesn't exist for that read. One
  exception: a supporting memory that was corrected, replaced or ended is reported by state, without its text.
- A `knownAsOf` read uses the observations and versions recorded by then. A read with an explicit past `asOf` leaves code
  freshness out and, if a returned memory has a code link, says so in `temporal.limitations`.
- Links are written and listed in their own profile. Recall and context over a parent include the children's warnings.
- Forgetting either memory deletes the link and its history at every cutoff, and a target nobody links to is removed.
  Deleting a profile deletes everything here.

## Acceptance

Tests use real SQLite and the fake parser. They cover:

- identical content indexed twice, and an edit to one method of an overloaded class, leaving links to other methods current;
- a uniform indentation shift, a rename with and without edits, a copy, and a path reused by another repository;
- a failed listing, an empty listing, an unreadable file, a failed parse and a partial batch, none of which report absence;
- a corrected, expired, forgotten and re-extracted supporting memory;
- a review racing an index update, and a bulk accept with one stale item;
- both cutoffs, source filters, parent and child spaces, forgetting and profile deletion;
- a changed warning delivered once, and an unlinked profile whose responses stay byte-identical.

No test may find a changed memory, validity, rank or `slept_at`.

## Limits

- Switching branches before a scan makes links look changed or missing until the next scan.
- When a supporting memory is forgotten, including because its source deleted it, the link disappears without a warning.
  Saying more would reveal that something was forgotten.

## Left to the builder

Names of DTOs, cursor encoding, console layout within existing patterns, and the split into tasks.
