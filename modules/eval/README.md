# eval

The `eval` module holds two measurements: the [context quality suite](#context-quality), which CI runs, and
Pieria's **LoCoMo benchmark harness**, which the rest of this page describes. The harness drives a *real running daemon* over
HTTP — booting the full daemon web stack on a throwaway database and POSTing to `/ingest/async` and
`/recall` exactly as a harness or the console would — then writes a JSON report and a self-contained
HTML rendering of it.

The harness exists because prompt changes, RRF weight tuning, and model swaps all affect quality in
non-obvious ways. Every such change should be measured, not guessed. Driving the real daemon (rather
than instantiating the services against a stub store) is what makes the numbers reflect the deployed
pipeline: sqlite-vec + FTS5 + graph + RRF fusion under the daemon's own configuration.

It has no application entry point of its own beyond the benchmark: it depends on the daemon's plain
jar (`:daemon` publishes both a `bootJar` and a `jar`) to boot `PieriaApplication`, and on `:shared`
for the HTTP request/response records it (de)serializes. The benchmark is **never run in CI** — it needs a local
dataset file and a reachable model provider. CI runs its adapter/config/renderer unit tests and the
context suite, none of which use the network.

## Context quality

Measures what `POST /context` delivers within a token budget, over a synthetic corpus and a deterministic
stub provider. [What it scores and why](../../docs/roadmap/shipped/context-evaluation.md).

```bash
# Development scenarios at both budgets, against the frozen result. Takes well under a minute.
./gradlew :eval:contextEval --args="--split=dev --budgets=1500,4000"

# The same change on scenarios it wasn't tuned on. Run this only once its parameters are final.
./gradlew :eval:contextEval --args="--split=held-out"

# Compare with an earlier report, which also shows each changed answer before and after.
./gradlew :eval:contextEval --args="--baseline=pieria-eval-reports/context-2026-12-29T15-00-00Z.json"

# Latency, on an otherwise idle machine. Never part of CI.
./gradlew :eval:contextEval --args="--latency=100 --cold=5"

# Accept a reviewed result as the new baseline.
./gradlew :eval:contextEval --args="--split=all --freeze"
```

The exit code is 1 when a case fails outright. The verdict in the report says whether a change may be promoted:
no aggregate loss of qualified recall, every lost case looked at, and an actual gain or saving. Explain a new
`incumbent.json` in the review; it has one line per case, so the diff shows what moved.

Scenarios are JSON in `src/test/resources/context/corpus`, one file per category. `ContextCorpus` documents the
fields and refuses unknown ones. Any edit changes the corpus digest, so freeze again and raise `version` when
an existing case changes meaning. Use invented content only, never text from a real profile.

## Running

```bash
# Quick smoke run: one conversation, its first three sessions, ten questions, no LLM judging.
./gradlew :eval:locomo --args="--conversations=1 --sessions=3 --questions=10 --no-judge"

# Representative subset, judged.
./gradlew :eval:locomo --args="--conversations=3 --questions=25"

# Full baseline, three runs averaged.
./gradlew :eval:locomo --args="--runs=3"

# Check what a slice actually selects before committing hours to it.
./gradlew :eval:locomo --args="--conversations=2 --sessions=4 --questions=20 --dry-run"

# All flags.
./gradlew :eval:locomo --args="--help"

# Re-render an existing report as HTML, without re-running the benchmark.
./gradlew :eval:locomoReport --args="pieria-eval-reports/evaluation-2026-08-11T10-00-00Z.json"

# What CI runs: the unit tests and the context suite.
./gradlew :eval:test
```

The dataset is not checked in (`datasets/` is git-ignored). Place `locomo10.json` under
`datasets/locomo/` at the repo root, or point `--dataset=<path>` at it. Reports land in
`pieria-eval-reports/` (also git-ignored) as a `.json` / `.html` pair sharing one timestamped name.

## Which pipeline gets measured

The daemon under test boots on a throwaway temp `PIERIA_HOME`, so the operator's real store is never
touched. That isolation has a consequence worth knowing: the saved providers and slots are in that
store, so **the run starts from the first-start defaults (a local Ollama provider and its default
models), not your installed models**. To benchmark other models, pass a models file:

```bash
./gradlew :eval:locomo --args="--models=models.json --conversations=1 --sessions=3 --questions=10"
```

```json
{"providers": [{"name": "remote", "dialect": "openai", "baseUrl": "https://api.openai.com", "apiKey": "sk-..."}],
 "slots": {"small": {"primary": {"provider": "remote", "model": "gpt-4o-mini"},
                     "fallback": {"provider": "ollama", "model": "qwen3.5:9b-mlx"}},
           "big": {"primary": {"provider": "remote", "model": "gpt-4o",
                               "inputPricePerMillion": 2.5, "outputPricePerMillion": 10.0}},
           "embedding": {"primary": {"provider": "ollama", "model": "mxbai-embed-large"}}}}
```

Slots name providers by `name`: one listed in the file, or the seeded `ollama`. A provider whose
name is already saved is updated in place. A slot left out keeps the seeded model, and a slot with no
`fallback` has none. A member may also carry `disabledEffort`, `enabledEffort` and the two prices.
Unknown fields fail the read, so a typo cannot silently benchmark the defaults. The file is applied
right after the daemon starts, and an embedding change is acknowledged, taking effect at the
daemon's next start. Keep the file out of git: it holds API keys.

`--config=<path>` still layers a properties file in as a Spring `spring.config.additional-location`,
for prompts, retrieval weights and the other settings that remain in files. It cannot redirect
storage: the temp-home paths are passed as command-line arguments, which outrank every config file.
Without it the run uses the bundled defaults, not your installed `pieria.properties`; the macOS
default path contains a space, so quote it inside `--args` (Gradle splits on whitespace):

```bash
./gradlew :eval:locomo --args="--config='$HOME/Library/Application Support/pieria/config/pieria.properties' --conversations=1"
```

The judge gateway boots against the same `--config` and `--models`, so faithfulness is judged by the
`big` slot that file names. The resolved provider and model names are recorded in every report's
`models` block.

The live daemon resolves the sqlite-vec `vec0` extension from the
classpath resources bundled by `:daemon`; if that fails on your platform, point
`pieria.vec.extension-path` (or `PIERIA_VEC_EXTENSION`) at your installed `vec0`.

## Configuration

| Flag | Default | Meaning |
|---|---|---|
| `--dataset=<path>` | `datasets/locomo/locomo10.json` | dataset file |
| `--config=<path>` | bundled defaults | daemon config file to benchmark against |
| `--models=<path>` | seeded local Ollama | JSON file of providers and slots to benchmark with |
| `--conversations=<n\|ids>` | all | first *n* conversations, or an explicit `conv-26,conv-30` list |
| `--sessions=<n>` | all | keep only sessions `1..n` of each conversation |
| `--questions=<n>` | all | questions per conversation, sampled evenly across the QA list |
| `--categories=<1,2,3,4,5>` | all | question categories to keep |
| `--runs=<n>` | `1` | repeat the benchmark and pool the results |
| `--recall-limit=<n>` | `10` | memories requested per recall |
| `--out=<dir>` | `pieria-eval-reports` | report directory |
| `--no-judge` | off | skip the LLM faithfulness pass |
| `--dry-run` | off | print the selected slice and exit, without booting the daemon |

**Cost model.** A full run is 10 conversations, ~5 900 turns and ~2 000 questions — hours against a
local model. Ingestion dominates and is *per conversation*, so `--conversations` and `--sessions` are
the real dials; `--questions` only trims the (much cheaper) recall phase.

Unknown flags and malformed values fail immediately rather than being ignored — a typo'd subset flag
would otherwise run for hours on the wrong slice. `--sessions` drops any question whose gold evidence
lives in a session that was cut, so a truncated run's score stays honest. `--questions` samples with a
stride rather than taking a head slice, because LoCoMo's `qa` array is loosely ordered by category.

## Key classes

| Class | Role |
|---|---|
| `BenchmarkRunner` | Entry point: parse config → boot daemon → run → judge → write JSON + HTML |
| `BenchmarkConfig` | The `--flag=value` surface, copied verbatim into the report |
| `LoCoMoBenchmarkAdapter` | Parses `locomo10.json` into `EvaluationFixture`s, applying the subset filters |
| `EvaluationFixture` | One conversation: the transcript to ingest and the questions to recall |
| `LiveDaemon` | Boots the real `PieriaApplication` web stack on a random loopback port + throwaway `EvalHome` |
| `EvalHome` | The throwaway `PIERIA_HOME` both in-process Spring contexts run against |
| `DaemonEvalClient` | HTTP client: `/ingest/async` + task polling, `/recall`, and a `/stats`-based vectorization barrier |
| `EvaluationRunner` | Per-conversation orchestration (ingest → await vectorization → recall); records, scores nothing |
| `EvaluationReport` | The report records and the aggregation helpers (`score`, `scoreByCategory`) |
| `EvaluationReportWriter` | Writes and reads the JSON report |
| `HtmlReportWriter` | Renders a report into a self-contained HTML page with Thymeleaf |
| `JudgeRunner` | Second pass: fills in the answer verdict and both funnel gates, and records its own spend |
| `LiveModelGatewayFactory` | Boots a minimal non-web Spring context to obtain the judge `ModelGateway` |

## Metrics

### Every question gets a three-way verdict

| Verdict | Meaning |
|---|---|
| `CORRECT` | conveys the gold answer |
| `WRONG` | asserts something else — a hallucination |
| `ABSTAINED` | declines to answer / reports insufficient memory evidence |

Refusing to answer and answering wrongly are **not** the same failure for a memory layer: one is a
fact that was never stored, the other is a fact invented. Collapsing them into one "unfaithful" bucket
hides which of the two a regression actually is, so the report keeps `accuracy`,
`hallucinationRate` and `abstentionRate` separate.

**Adversarial (category-5) questions invert this.** LoCoMo's `adversarial_answer` is the trap the
question baits — the fact is real but belongs to the *other* speaker — so declining is the correct
outcome and asserting the trap is the failure. Roughly a quarter of the corpus is category 5; scoring
`adversarial_answer` as gold inverts the metric for all of it.

### And is scored at three gates, not one

A single accuracy number cannot say *where* a question was lost, so each one is also scored as a
funnel:

| Gate | Question it answers | Judged over |
|---|---|---|
| 1 · extracted | did the gold fact survive ingestion at all? | the stored-memory shortlist |
| 2 · retrieved | did recall surface a memory carrying it? | the recall result |
| 3 · answered | did synthesis state it? | the answer verdict |

Gates 2 and 3 are **conditional** on the gate before them, so an extraction policy that deliberately
discards conversational detail no longer looks like a ranking regression. Gate 2 is never asked when
gate 1 failed — blaming retrieval for a fact that was never stored would point at the wrong stage.
Adversarial questions skip both gates (no gold fact exists to find) and are excluded from their
denominators.

Gate 1 is judged over a **lexical shortlist** of the 20 stored memories most token-overlapping with
the gold answer and evidence, not the whole corpus, so the prompt stays bounded. The shortlist only
has to rank the right memory into the top slice — it decides nothing, which is why token overlap is
sound here and was useless as the old pass/fail evidence matcher (measured containment against
extracted memories tops out near 0.5, under any threshold worth setting).

Every metric is reported overall, per LoCoMo category (1 multi-hop, 2 temporal, 3 open-domain,
4 single-hop, 5 adversarial), and per conversation. The overall and per-category figures pool every
question (a micro-average); the per-conversation figures cover that conversation's questions only.

### Cost is reported, not estimated

Every report carries what the run actually spent, in provider-reported tokens, split three ways:

| Line | Covers |
|---|---|
| `pipelineSpend` | the daemon under test — extraction, verify, graph, embedding, synthesis |
| `judgeSpend` | scoring: the answer verdict and both funnel gates |
| `spend` | the two combined — what the run cost |

The split matters because **judging is roughly half the bill** on a hosted provider: it runs on the
synthesis tier and issues ~2.3 calls per question. Seeing that as its own line is what makes
`--no-judge`, or pointing the judge at a cheaper model, an informed choice rather than a guess.

Pipeline spend is read from the daemon's own `/stats` counters, which cost each tier server-side.
Judge spend cannot be: the judge gateway runs outside the daemon, so `InferenceUsageSink` hands it a
no-op accumulator and discards the writes. `JudgeRunner` therefore binds its own accumulator and
costs the result with the same prices, read from the benchmarked slot assignments.

**Dollars require prices.** Token counts always appear; cost is zero unless the slot assignments in
the `--models` file carry `inputPricePerMillion` and `outputPricePerMillion` (dollars per 1M tokens, as
in the example above), and the report says which case it is rather than letting a zero read as a free
run. Each call is priced with the assignment of the model that served it.

Spend is **summed** across `--runs`, not averaged: every repeat ingests into a fresh profile and is
paid for in full.

### Scoring is a separate pass

The daemon run records raw material only — the synthesized answer, the retrieved memories, the whole
stored corpus and each question's extraction shortlist — and `JudgeRunner` scores all of it afterwards
with a judge `ModelGateway` (booted only after the daemon under test has shut down, so the two never
compete for the provider). A written report therefore carries everything needed to be **re-judged with
a different judge model without re-driving the expensive run**. Until that pass runs — or with
`--no-judge` — `verdict` is `null` (unjudged) and both gates are `null`.

Extraction precision/recall are deliberately **not** reported: LoCoMo ships no gold extraction set, so
they would be vacuous. Gate 1 measures per-question coverage instead, which is what the question
actually needs.

## Ingestion details

Ingestion is driven through the daemon's async endpoint (`POST /ingest/async` + task polling), because
a conversation's extraction pipeline can take many minutes on a local model — too long for a single
blocking request. The task reports only the stored **count**, which is what the report records.

LoCoMo is a historical corpus — 2023 conversations ingested today — so the harness tells the daemon
when each turn was spoken, in two complementary ways:

1. **The session date is prefixed to the turn text** — `[1:56 pm on 8 May, 2023] Caroline: …` — so
   every chunk the daemon extracts from carries the date in-band. The gold evidence text the harness
   scores against deliberately keeps the *undated* turn body, so the prefix does not influence the
   retrieval metrics.
2. **The session date is sent as the turn's `MessageDto.timestamp`.** This is the one that matters for
   relative dates: `TranscriptNormalizer` resolves them deterministically in Java — replacing
   "yesterday"/"today"/"tomorrow" with an ISO date and periods at their own granularity
   (`"next month"` → `"June 2023"`) — and without a timestamp it anchors on the ingest wall clock. A 2023
   "yesterday" then lands in the current year, three years off, before the model ever sees the turn.
   Periods are the larger share: across LoCoMo they appear in 260 turns against 101 for
   yesterday/today/tomorrow.

Both are needed. The prefix alone is not enough — the normalizer runs first and wins. Without either,
LoCoMo's category-2 (temporal) questions, whose gold answers *are* dates, are unanswerable by
construction.

See `docs/eval/BASELINE.md` for the baseline protocol and the results table.
