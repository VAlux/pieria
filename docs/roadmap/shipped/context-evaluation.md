# Context quality evaluation

- **Status:** shipped, December 2026
- **Supports:** [context and knowledge quality](../context-and-knowledge-quality.md)
- **Roadmap:** [README](../README.md)

## Goal

Tell whether a change to budgeted context gives an agent more usable facts for the same tokens, before the
change becomes the default.

## Why

A hit whose answer was cut out of the text is a miss, a disputed date without its warning is unsafe, and a
session that says nothing repeats nothing. Coverage and cost have to be read together.

## Decisions

- **The rendered text is scored,** claim by claim, as an agent reads it. Metadata is used only to know which
  handles are claims, and to look for exposure.
- **A loss is a score, a failure is not negotiable.** An overflow, a token count that is off, forbidden text, a
  missing or unexpected warning, a revision that doesn't hold, a wrong outcome or a blank answer to a question
  with an answer fails the run at any budget.
- **Two comparisons.** Packing alone: whole memories in the same order until one doesn't fit, paying for the same
  labels and warnings. End to end: a frozen result for every case, so one case's gain can't hide another's loss.
- **Everything runs through public routes** of a real daemon on a throwaway store. The provider is a stub inside
  the harness, reached through the ordinary Ollama setting, so the daemon has no test seam.
- **A run must repeat exactly.** Every play has spaces of its own and deletes them, because word statistics span
  the whole database. Distractors differ in length, because the daemon breaks ranking ties by random ids.
- **The corpus is synthetic.** It compares versions of Pieria and says nothing about real-world usefulness.

## What shipped

- **Corpus:** 63 scenarios in seven categories (code decisions, documents, schedules, competing sources, sessions, trace remedies, file context),
  each with development and held-out cases. A family of related scenarios stays in one partition.
- **`./gradlew :eval:contextEval`:** a JSON report and a self-contained page with rates and their counts, lost
  facts with a reason, and changed answers before and after. `--latency` and `--cold` time requests separately;
  `--models` measures real providers, labelled as an experiment.
- **`incumbent.json`:** the frozen result. `--split=all --freeze` replaces it, and refuses a run with failures.
- **In CI:** `ContextSuiteTests` plays the whole corpus offline. It fails on any failure, on a lost case, and when
  aggregate qualified recall falls at either budget. The scorer is tested with deliberately broken answers, and a
  gateway test checks that the MCP tool prints the daemon's text unchanged.

## First frozen result

Before the trace remedies and file context were added; their cases changed no earlier one.

Qualified recall, with the whole-memory prefix beside it. The prefix covers only questions outside sessions, so
its denominator is smaller.

| Partition | Budget | Context | Whole-memory prefix |
|---|---|---|---|
| Development | 1,500 | 98.1% (52/53) | 84.2% (32/38) |
| Development | 4,000 | 96.2% (51/53) | 92.1% (35/38) |
| Held-out | 1,500 | 95.7% (44/46) | 83.3% (30/36) |
| Held-out | 4,000 | 95.7% (44/46) | 91.7% (33/36) |

Conflict, freshness and session coverage are complete, with no exposure. Freshness rests on only three claims.
At each budget, unseen delivery repeated none of its 902 tokens in later turns. Complete answers to the same turns repeated 2,459 of 2,915.

## Open work

- **Several long memories.** When three long files each hold one needed fact, a larger budget delivers fewer of
  them: two of three at 1,500 tokens, one of three at 4,000 (`three-long-files`, `three-long-reports`). The extra
  room seems to go to more paragraphs of the first files. The other loss, `answer-in-other-terms`, is an answer that shares
  few words with its question. A change to the selector should be aimed at these.
- The stub ranks by shared word stems, so ranking quality with a real embedding model isn't covered.
- Latency hasn't been recorded on a documented machine with real providers.

## Built in

- [`evaluation/context/`](../../../modules/eval/src/main/java/dev/alvo/pieria/evaluation/context/),
  [corpus and incumbent](../../../modules/eval/src/test/resources/context/),
  [how to run it](../../../modules/eval/README.md#context-quality)

## Design

- [Design 05](../../superpowers/specs/2026-12-25-05-context-evaluation-design.md)
