# Wiki: subjects, outline and articles

- **Status:** shipped, December 2026 (phase 22), off by default. Replaces the lazy wiki of phase 15.
- **Supports:** [M3 Space overview](../m3-space-overview.md)
- **Roadmap:** [README](../README.md)

## Goal

A readable wiki of what a space knows: a home page, a short list of real topics, and articles that cite
the memories behind them.

## Why

The first wiki never produced an article on any profile. The live store held none on 2026-12-16.

- **It never caught up.** Every change to the store restarted a full scan, and articles waited for the
  scan to finish.
- **Its pages weren't topics.** There was one page per topic key and per raw entity: 24,000 pages from
  27,000 memories in one space, most with a single memory.
- **Its format couldn't hold technical content.** No lists, no tables, no code.

## Decisions

- **The wiki is a stage of [sleep](sleep.md).** No worker watches the store. `POST /wiki/build` runs the
  same stage on request.
- **Pages are subjects.** Java merges graph entities that name the same thing. Topic keys play no part,
  and generic names never become subjects.
- **The big model decides what is a topic, within a budget.** A page needs at least five memories
  (`min-page-support`) and a `topic` decision. A space gets about the square root of its memory count,
  from 8 to `max-pages` (80). The rest become glossary entries or stay hidden but searchable.
- **The outline is written once,** and again only when the set of pages has drifted by more than 20%.
- **An article is stale exactly when its evidence changed.** It stores a signature of what it was
  written from, so nothing is recalled to decide. A new or changed
  [conflict](unresolved-conflicts.md) on that evidence makes it stale too.
- **Java repairs an article rather than rejecting it.** It refuses only an empty one, one with no valid
  citation, or one with more than 40% uncited prose.
- **Forgetting reaches the wiki at once.** Every article that was shown the memory is suppressed, whether
  it cited it or not.
- **Each space has its own wiki.** A parent's doesn't read its children.

## What shipped

1. **Subjects.** Entities merge on equal names (word order, plurals and punctuation ignored), or when
   both their words and their memories overlap by half. A cluster joins the subject that holds 70% of
   its memories, or becomes one.
2. **Curation.** The top 300 candidates are judged in batches: keep, merge, child of another topic, or
   drop, each with a reason. A decision is asked again when support grows by half, a name changes, or
   after 30 days. A renamed topic is still found by its old name.
3. **Outline.** 3–12 sections, at most two deep. Java places every page exactly once. With no model,
   there is one "Topics" section.
4. **Articles.** Home first, then up to 20 stale or missing pages per run, the best supported first.
   Opening any other page writes it.

**Evidence** is the subject's own memories, then a recall on its title and aliases, then past values for
the History section. Traces, tasks, code summaries and cluster memories stay out. Outside sources that
are switched on come in with their label, and the page lists them.

**When it stops early,** the result says why: `model-unavailable`, `invalid-curation` or `woke`. Decisions
already made are kept, and curation never stops the writing.

**Surfaces:** the `/wiki` endpoints, and the console's wiki with "Why these topics?", which shows what
became of every candidate.

### Settings

`pieria.wiki.*`. The first four can be set per space.

| Key | Default |
|---|---|
| `enabled` | false |
| `min-page-support`, `max-pages` | 5, 80 |
| `articles-per-run` | 20 |
| `curation-candidates`, `curation-batch`, `recurate-days` | 300, 40, 30 |
| `input-tokens`, `output-tokens`, `timeout-seconds` | 12000, 3000, 300 |
| `outline-drift`, `recall-limit` | 0.2, 30 |

## Out of scope

- Editing articles by hand.
- Injecting a summary at session start. A session gets a pointer to the store and asks for what it needs
  ([why](../../OPTIMIZATIONS.md)).

## Open work

The release evaluation, reading across child spaces, and better name merging are in
[M3](../m3-space-overview.md#carried-over-from-shipped-work). Wiki tools for agents are in
[M7](../m7-pieria-agents.md).

## Built in

- [`wiki/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/wiki/),
  [`console/src/features/wiki/`](../../../console/src/features/wiki/)

## Design

- [Topic curation](../../superpowers/specs/2026-12-18-wiki-topic-curation-design.md),
  [outside sources](../../superpowers/specs/2026-12-18-outside-content-in-clusters-and-wiki-design.md),
  [plan](../../superpowers/plans/2026-12-16-wiki-v2.md)
- [Exploration](../../LAZY_WIKI_EXPLORATION.md) behind the first wiki, kept as background
