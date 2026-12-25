# M3 — Space overview

- **Status:** agreed with the owner; not yet designed
- **Depends on:** [M1 Now](m1-now.md), whose summary the overview shows
- **Unblocks:** [M7 Pieria agents](m7-pieria-agents.md)
- **Roadmap:** [README](README.md)

## Goal

One place that shows **the whole picture of a space**:

- what topics it holds and how they relate;
- the people, organizations, projects and places in it;
- where its knowledge comes from and how fresh it is;
- what has changed lately;
- what matters now.

## Why

The owner wants "the full overview over the space" next to the Now screen. Now answers "what needs
me". The overview answers "what do I know, and how is it organized". Together they cover the
*systematize* and *represent* parts of the new purpose.

## What exists today

- **Clusters:** nested, overlapping memory clusters with syntheses
  ([graph and clusters](shipped/graph-and-clusters.md)), refreshed by
  [sleep](shipped/sleep.md).
- **The wiki:** a home page, an outline of topics the big model chose, and cited articles, written
  during sleep or when opened ([wiki](shipped/wiki.md)). It's still opt-in
  (`pieria.wiki.enabled=false`), and its release-quality evaluation is pending.
- **The knowledge graph:** entities and relations
  ([graph and clusters](shipped/graph-and-clusters.md)), with a console graph view.
- **Sources:** status and run history per source in the console.
- **Space tree:** recall already reads across a space's children
  ([space tree](shipped/space-tree.md)).
- **Overview page:** today's [Overview](../../console/src/features/overview/OverviewPage.tsx) is
  an operator summary: memory mix, recently learned, recent activity, failures.

## Scope

- **Library:** the wiki's outline as the space's topic tree, with the cluster hierarchy behind it.
  The wiki turns on by default after its evaluation passes.
- **Entity pages:** people, organizations, projects and places from the graph, each showing what
  is known about them and where it came from.
- **Source coverage:** which sources feed the space, how fresh each is, and how much each
  contributed.
- **Timeline:** what was learned, changed or contradicted over time, read from the bi-temporal
  history.
- **Now summary:** counts per Eisenhower group and the top items, linking to [M1](m1-now.md).
- **Child spaces:** the overview of a parent space includes its children, labelled by owner.
- **Personal-knowledge evaluation set:** a small, hand-labelled set over the owner's own data for
  judging the overview, the wiki and Now (see the roadmap's
  [quality section](README.md#cross-cutting-quality-and-evaluation)).

## Out of scope

- Editing knowledge inside the overview, beyond the corrections M1 already allows.
- Exporting the wiki to Obsidian. That's an integration, considered with
  [M5](m5-personal-connectors.md).

## Exit criteria

- For the owner's own spaces, the overview answers four questions without opening the Memories
  page:
  - What's in here?
  - Who's in here?
  - Where did it come from?
  - What changed this week?
- Wiki release evaluation passed, and wiki on by default.
- `./gradlew test` and the console tests pass.

## Builds on

- [`modules/daemon/src/main/java/dev/alvo/pieria/cluster/`](../../modules/daemon/src/main/java/dev/alvo/pieria/cluster/)
- [`modules/daemon/src/main/java/dev/alvo/pieria/wiki/`](../../modules/daemon/src/main/java/dev/alvo/pieria/wiki/)
- [`modules/daemon/src/main/java/dev/alvo/pieria/graph/`](../../modules/daemon/src/main/java/dev/alvo/pieria/graph/)
- [`console/src/features/wiki/`](../../console/src/features/wiki/),
  [`console/src/features/graph/`](../../console/src/features/graph/),
  [`console/src/features/overview/`](../../console/src/features/overview/)

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Space overview (design, with a visual mockup) | not started | — |
| Wiki release evaluation and default-on | not started | [scope below](#carried-over-from-shipped-work) |
| Cluster recall benchmark | not started | [scope below](#carried-over-from-shipped-work) |

## Carried over from shipped work

- **Wiki release evaluation.** On a sparse, a code-heavy and a conversation-heavy space, review
  whether topics are easy to find, how often pages come and go, unsupported claims, missed updates and
  total model cost. A person reviews grounding and navigation.
- **Cluster recall benchmark.** Compare recall over the cluster hierarchy with flat clusters and with
  original memories only: answer coverage, unsupported claims, repetition, latency and cost. The
  hierarchy already runs in recall, but nothing yet shows that it helps.
- **Cluster editing in the console.** Changing members, dissolving, restoring and revision history work
  only through the API and `pieria cluster`. "Split / merge" in the console is a disabled button.
- **Child spaces in the wiki, clusters and graph view.** Each reads one space today. This milestone's
  overview is the first to need more.
- **Better name merging.** Subjects merge on their words and shared memories. Compare names by
  embedding only if the evaluation shows too many duplicates.

## Open questions

- **What should the overview open on?** A topic map, a timeline, or a dashboard of panels. Decide
  from mockups.
- **Which entity kinds are first-class?** People are certain. Are organizations, projects, places
  and things too?
