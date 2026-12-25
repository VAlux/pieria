# Knowledge graph and clusters

- **Status:** shipped, May 2026 (graph, phase 8) and autumn 2026 (clusters, phase 11)
- **Supports:** [M3 Space overview](../m3-space-overview.md), the [wiki](wiki.md)
- **Roadmap:** [README](../README.md)

## Goal

Connect memories to the people, projects and things they mention, and group related memories into
topics that can be read as a whole.

## Why

Text and vector search find memories that look like the question. They miss what is connected to the
answer, and they can't show the shape of a whole subject.

## Decisions

**Graph**

- **Every edge belongs to a memory.** When that memory isn't visible, neither is the edge.
- **It is a helper, never a gate.** A failed graph extraction never fails ingestion, and a failed graph
  channel never fails recall.
- **Java normalizes names and computes ids,** not the model.

**Clusters**

- **Original memories stay as they are.** A cluster never merges or retires them.
- **Clusters nest and overlap.** The limits are four levels, five direct parents, 20 direct members and
  500 distinct originals. Cycles are refused.
- **Evidence counts once,** however many paths lead to it. Citing a memory doesn't prove its detail is
  covered.
- **The person's edits hold.** A detached member isn't reattached automatically, and a dissolved group
  isn't recreated straight away.
- **Recall never generates.** It reads summaries that already exist.

## What shipped

- **Graph extraction** during ingestion, a `GRAPH` recall channel that runs after the first channels
  and starts from their results, and a graph view in the console.
- **Cluster building** from topic keys, shared entities, text and vector neighbours. The small model
  checks that a group is coherent and the big one writes the summary, from at most 8,000 tokens into at
  most 1,200. An automatic cluster needs three distinct originals.
- **Claims traced to their sources,** and summaries refreshed from the bottom up when evidence changes.
- **Durable runs** that pause, resume, survive a restart and retry a failure up to three times.
  [Sleep](sleep.md) starts them; the old 02:00 schedule is gone.
- **Recall across levels.** A parent appears only when it adds something its children don't. The
  original comes back when a summary leaves out the matching detail.
- **Outside sources** feed clusters while their `synthesis` switch is on, and the summary records them
  ([design](../../superpowers/specs/2026-12-18-outside-content-in-clusters-and-wiki-design.md)). A
  cluster left with too little evidence goes dormant, not failed.
- **Surfaces:** `/v1/profiles/{name}/clusters` and `pieria cluster`, with membership edits, dissolving,
  restoring and revision history. A write needs the expected revision, or gets a 409. The console shows
  clusters and can start a run, regenerate and rename.

## Open work

- The benchmark that shows whether the hierarchy helps recall, and cluster editing in the console, in
  [M3](../m3-space-overview.md#carried-over-from-shipped-work).
- Cluster tools for agents, in [M7](../m7-pieria-agents.md).

## Built in

- [`graph/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/graph/),
  [`cluster/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/cluster/)
