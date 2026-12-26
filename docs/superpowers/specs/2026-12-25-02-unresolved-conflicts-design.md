# Unresolved contradictions

Design 02 of 9 · 2026-12-25 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

**Implemented** on 2026-12-26 in [Unresolved conflicts](../../roadmap/shipped/unresolved-conflicts.md).

Extends [bi-temporal validity](../../roadmap/shipped/bi-temporal-truth.md) and [01](2026-12-25-01-context-budget-design.md).

## User outcome

A contract says April 30 and a vendor email says March 31. Both remain valid evidence. A person
can record the disagreement, see it wherever either date is used and explain that March is the
notice deadline. If April was actually a transcription error, the person can correct the assertion
through the existing revision flow. The two actions have different effects.

## What qualifies

The first release adds explicit, person-created links between two distinct assertion revisions
in the same profile. Allow different sources, including own and outside evidence, for this
explicit comparison only. A link cannot supersede, merge or change either source. Do not compare
siblings automatically. A three-way dispute consists of the pairs actually reported.

Keep `ConflictJudge` and same-source semantic supersession unchanged. An uncertain model verdict,
a timeout or a shared topic is insufficient to open a dispute. Sleep may later propose pairs
for review with grounded quotes from both sides. That extension requires separate precision tests.
No extra model calls or changes to Sleep stamps are needed here.

## Persistence and visibility

Add a conflict identity unique on owner and the sorted pair of revision IDs. Store append-only
versions with a version ID, action (`open`, `explain`, `reopen`), author, reason, optional explanation
and recorded transaction bounds. Acquire the writer lock, validate both sides and expected
version, then use the existing transaction sequence. A repeated create in reverse order returns
the existing link without overwriting the original reason.

At the requested watermark select the version then visible. The conflict is open at world time T
exactly when that version is open or reopened and both referenced revisions are visible at T.
An explanation closes it from that recorded time. A bounded override may suppress and later
restore an open link. A replacement revision never inherits the old link. History shows the
original pair at earlier cutoffs. Keep the explanation available in authorized history.

Both sides must pass all filters for the particular surface. The pair never broadens access.
Forgetting either side immediately suppresses the link at every cutoff and purges associated
free text. Invalidate context handles and suppress cached articles containing the warning until
safe to render. Deleting a profile removes all its links.

## API and surfaces

- `POST /conflicts` accepts `leftRevisionId`, `rightRevisionId` and a nonblank `reason` up to 1,000
  characters. Validate distinct visible sides. Reject self-links with 400 and hidden sides with 404.
- `GET /conflicts` defaults to open pairs. Accept `state=open|explained|all`, standard time and
  source filters and cursor pagination. Return both authorized excerpts, citations, owner, version,
  state and reason. `GET /conflicts/{id}` includes the permitted version history through the cutoff.
- `POST /conflicts/{id}/explain` requires `expectedVersionId` and a nonblank explanation.
  `POST /conflicts/{id}/reopen` requires that version and a new reason. Return 409 on a concurrent
  edit or if the referenced revision changed. Re-read before retrying. No agent write tool in v1.
- Show a **Disputed** badge with a comparison drawer on memory details, Now and the space overview.
  Preserve urgency and personal corrections. Never choose a winning deadline from the link.
- Attach optional structured warnings to recall and cite both sides when synthesizing an affected
  claim. Render reasons as quoted data. For [context](2026-12-25-01-context-budget-design.md), bundle a concise notice and counterpart
  handle with each affected claim even if the counterpart ranked below the limit. If the bundle
  cannot fit, omit the claim. Combine repeated notices once when both sides are present.
- For wiki and cluster evidence, respect each source's synthesis eligibility. Include the visible
  conflict versions in affected generation signatures. Queue regeneration on change. Until refreshed,
  label existing affected material as disputed and show current notices alongside it. If stored
  prose incorporates a now-hidden side or a withdrawn reason, suppress it until regenerated.
  Never reuse a synthesis across a filter that excludes one of its inputs. Preserve
  byte-identical prompts and response shapes when no visible links apply.

## Acceptance

- Verify two-source comparison, reversed duplicate creation, competing explanations and reopening.
  Query before and after explanation using the same world time and different knowledge cutoffs.
- Test a temporary override, correction, profile move, hidden child, synthesis switch, `ownOnly`,
  forgetting and an excluded counterpart. No count, title, generated explanation or omission leaks.
- A one-item context carries the warning. A too-small budget never returns the bare claim.
  Replay existing keyed replacement, Sleep and Now tests with no conflicts and unchanged results.
