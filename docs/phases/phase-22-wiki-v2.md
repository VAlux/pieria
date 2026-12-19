# Phase 22 — Wiki v2: subjects, outline and articles as a sleep stage

## Status

Implemented. Supersedes the projection, page model and article pipeline of
[Phase 15](phase-15-knowledge-graph-wiki-synthesis.md). Implementation plan:
`docs/superpowers/plans/2026-12-16-wiki-v2.md`.

## Context

The Phase 15 wiki never produced an article on any profile. The live store on 2026-12-16 held
0 `wiki_jobs` and 0 `wiki_versions`. There were three causes.

1. **Projection never converges.** `WikiProjectionService.tick` restarts a full seed + assign +
   pages scan whenever a profile's `wiki_changes` watermark moves, and that watermark moves on
   every embedding write, edge insert or delete, and assertion revision. The change-log readers
   (`changes()`, `factPeers()`, `checked()`) were never wired. Each memory costs one write
   transaction (measured 7–15 per minute). Articles are gated on `checkpoint == watermark` for
   the whole profile. pieria and codemie-dev were still projecting scan snapshots from Dec 4–5.
   The console's "0 / 225,404" is a global change-log sequence, not a count.
2. **The page set is the extraction schema, not the subject matter.** There is one page per
   `topic_key` (a supersession slot) and one per raw graph entity:
   - jgpt: 511 pages from 111 memories, 78% of them with a single memory.
   - pieria: 24k pages from 27k memories, 72% with fewer than 2 memories and only 188 with 10 or more.
   - codemie-dev: 57k pages from 24k memories.

   Aliases are never merged: "ukraine", "regions in ukraine" and "ukrainian administrative
   regions" are separate pages. Generic entities ("path", "random", "command") get pages.
   Navigation groups pages by key namespace and entity type.
3. **The article format cannot hold technical content.** Inputs are 1–2 memories in hash
   order, and the prompt is an 11-line "concise" instruction. Output is JSON paragraphs with
   no newlines, so lists, tables and code blocks are impossible. Any `<` or `>` rejects the
   whole article. Citations render as `[E1](#source-E1)` and every link reads "Related page".

## Decisions

- **The wiki is a stage of sleep.** It runs after graph, contradictions and clusters. Sleep
  already selects incrementally, resumes after interruption, yields to activity and owns the
  model budget. The always-on projection worker, its change log and all of its triggers are
  removed. An on-demand `POST /wiki/build` runs the same stage outside sleep.
- **Pages are subjects, not keys.** A subject is a group of graph entities that name the same
  thing, merged deterministically in Java. Active clusters attach to a subject or become one.
  A subject becomes a page only if it has enough support (at least `minPageSupport`, default 5,
  distinct memories) and the big slot decides it is a `topic` in the curation phase. The page
  count is capped by a budget of `round(sqrt(eligible memories))`, at least 8 and at most
  `maxPages` (default 80). A page over the budget becomes a glossary entry under its nearest
  kept page by centroid, else hidden. A `child` is a glossary entry on its topic's page. Dropped
  and undecided candidates are hidden, and so are subjects that are not candidates unless a page
  holds at least half of their memories. Hidden subjects stay searchable. See the
  [design](../superpowers/specs/2026-12-18-wiki-topic-curation-design.md). Generic names and
  CLI flags never become subjects. `topic_key` plays no part in the structure.
- **Navigation is an outline written once per profile.** One big-slot call turns the page
  subjects into 3–12 sections, nested at most two deep. Java validates it: unknown ids are
  dropped, every page is placed exactly once, and leftovers go to "Other topics". It is
  regenerated only when the page set drifts more than `outlineDrift` (default 0.2, as
  page-set Jaccard below 0.8) from the page set the outline was generated for, which stays the
  baseline while smaller changes place each new page deterministically in the section of its
  first related page: its nearest page by centred centroid, cosine at least 0.3. With no model,
  a fallback outline (one section, "Topics", with every page by prior) keeps the wiki
  navigable; the next refresh tries the model again. `POST /wiki/build?force=true` asks the
  model again about every curation candidate and forces regeneration. The prompt holds the
  pages with the highest prior that fit `inputTokens`; reconciliation places the rest.
  A **Home** article summarises the profile.
- **Articles are Markdown, written from gathered evidence.** Evidence is the subject's own
  memories plus an `EVIDENCE`-tier recall on its title and aliases, limited to the profile's
  own memories and memories from switched-on outside sources. Past values of keyed facts (validity ended, never forgotten) feed a "History"
  section, and cluster claims are included. Command-log (trace) memories, tasks, code-summary
  memories and cluster memories are excluded. Memories from outside sources with their `synthesis`
  switch on are included and each evidence item carries its `source`; the outside-evidence rule and
  labels enter the prompt only when such evidence is present, so own-only prompts are unchanged. See
  [the design](../superpowers/specs/2026-12-18-outside-content-in-clusters-and-wiki-design.md).
  The model writes Markdown that may contain lists, tables and fenced code, cites with `[^E3]` and links pages with `[[subject-id]]`. The Java
  validator repairs rather than rejects:
  - unknown citations and links are removed;
  - external links survive only if the URL appears in cited evidence;
  - images and footnote definitions are stripped.

  It rejects only blank output, output with no valid citation, or output where more than 40%
  of prose blocks are uncited. Raw HTML is never rejected, because the console renders with
  `html: false`.
- **When articles are written.** Each sleep writes the Home article and then up to
  `articlesPerRun` (default 20) stale or missing pages in descending prior. A page whose
  reply failed validation twice goes after every other stale page until its signature changes
  (remembered in memory only). An article call that outlives `timeoutSeconds` ends the run as
  `model-unavailable`. A write re-reads the current article once it holds the daemon-wide write
  turn and skips one already written from the same signature. Any other page is written when
  first opened, through a task; glossary and hidden subjects are never written (409
  `not_a_page`). "Write now" forces a rewrite, optionally with a named big-slot member.
- **Staleness is cheap.** An article stores the subject signature it was written from: a hash
  of the subject's sorted memory ids and the synthesis ids of its attached clusters. The article
  is stale exactly when that signature differs from the current subject's. No recall runs to
  decide freshness.
- **Invariants kept from Phase 15.** All evidence uses the shared temporal predicate at one
  snapshot. Forgetting a memory suppresses every article written from it, through the trigger
  that drops the memory from its subjects, and never restores competing facts. Every memory the
  model was shown is recorded in `wiki_article_citations`, cited or not, because uncited prose
  may still use it; the Sources list shows only the cited ones. A cited memory that is no longer
  visible (a past value) is shown as the article's evidence recorded it. Memories from
  outside sources are cited with their `source`, and a page exposes `outsideSources`; switching a
  source off or on makes the affected articles stale. The wiki stays per profile: a parent profile's wiki does not
  read its children. Every article records `generated_by`.
- **No migration of v1 data.** No v1 article exists. V19 drops every `wiki_*` table and
  trigger, then creates the v2 schema. Stored profile overrides that still carry v1 wiki keys
  must keep loading; the old keys are ignored.

## Design

### Subject resolution (`SubjectResolver`, pure Java)

The inputs are the subject entities and clusters at one snapshot:

- `EntityStat(entityId, name, type, memoryIds)` for every entity with an edge to a visible
  memory (own or from a switched-on outside source) that is not a cluster, task or trace memory;
- `ClusterStat(clusterId, title, synthesisId, memoryIds)` for active clusters.

1. **Filter.** Drop an entity whose normalized name is shorter than 3 characters, is
   numeric-only, starts with `-`, or is in `SubjectNames.STOP`:
   `data, path, paths, file, files, command, commands, value, values, name, names, user, users,
   random, type, types, item, items, list, result, results, output, input, option, options,
   thing, things, error, errors, default, example, examples, test, tests, method, function,
   class, field, parameter, parameters, argument, arguments`.
2. **Key.** Lowercase the name and split on non-letter, non-digit characters. Drop the stop
   words `the, a, an, of, in, for, on, to, and, with`. Singularize tokens longer than 3 that end
   in a single `s`. The key is the sorted, de-duplicated tokens joined by a space. Entities also
   merge on equal compact keys (`SubjectNames.compact`: lowercase letters and digits only, one
   trailing `s` dropped from a name longer than four characters that does not end in `ss`), so
   "document-readers" and "DocumentReaders" join. A path-like
   name (one containing `/`, or ending in `.java`, `.kt`, `.ts`, `.py`, `.md`, `.txt`, `.json`,
   `.sh` or `.sql`) has kind `code`, and its key is the lowercased name.
3. **Merge** with union-find. Two entities merge on equal keys, or when key-token Jaccard and
   memory-set Jaccard are both at least 0.5. Candidate pairs come only from an inverted index
   of tokens; a token shared by more than 200 entities is skipped.
4. **Canonical entity.** The canonical entity of a group is the one with the most memories,
   ties broken by the shorter name and then the id. A group keeps the id of the existing
   subject whose entity set overlaps it most. Otherwise its id is
   `Hash.hash128(profileId, "subject", canonicalEntityId)`. The title is the canonical name,
   title-cased word by word for non-code subjects and verbatim for code.
5. **Clusters.** An active cluster with at least `minPageSupport` memories attaches to the
   subject that already holds 70% or more of its memories. Otherwise it becomes its own
   subject of kind `cluster`, with id `Hash.hash128(profileId, "cluster", clusterId)` and the
   cluster's title.
6. **Measures.** `support` is the number of distinct memories. `places` is the number of distinct
   sessions they sit in; a memory with no session is its own place. `prior` is
   `support * ln(1 + places)`. `share` is the subject's memories as a percentage of all eligible
   memories. Prior replaces the old centrality, which rewarded subjects that co-occur with many
   others.
7. **State.** Resolution leaves every subject `hidden`. The curation phase then decides which
   subjects become `page` or `glossary` (see "Curation").
8. **Signature.** `Hash.hash128` of the sorted memory ids and the sorted synthesis ids of its
   attached clusters.

### Curation

Curation runs between subject resolution and the outline. The stage order is subjects,
`curation`, outline, articles.

- **Candidates.** Subjects with `support >= minPageSupport` (kind `code` needs 2x), the top
  `curationCandidates` (default 300) by prior.
- **Hints.** For each candidate: up to 5 centroid neighbours (centred cosine of at least 0.3)
  and 3 memory samples of at most 240 characters. Samples from an outside source carry their
  `source` label.
- **Decisions.** `TopicCurator` asks the big slot for one decision per candidate: keep
  (optionally under a new title), merge into another topic, child of another topic, or drop,
  each with a short reason. `CurationValidator` checks the reply and cuts the reason to one
  line of at most 300 characters. Decisions are stored in `wiki_curation`.
- **Batches.** `curationBatch` (default 40) candidates per call, shrunk to fit `inputTokens`.
  A candidate whose prompt alone never fits is skipped with a warning. Each batch prompt lists
  up to 150 already kept topics under their decided titles. A batch whose reply fails
  validation is retried once at half its size, its front half by prior; when that half
  succeeds, the run goes on. A lost model, a timeout or a failed retry ends curation for the
  run, and `wake` is polled before each batch, so an automatic sleep yields between batches.
  Decisions saved before the stop stay. Curation never stops article writing.
- **Re-ask.** A candidate is asked again when it has no decision, its support is 1.5x or more
  its support at decision time, its raw name or aliases changed (compared lowercased), its
  decision is older than `recurateDays` (default 30) or has no timestamp, its target is gone, or
  the build is forced.
- **Apply.** `Curation.apply` follows merge, child and drop chains. The memories of a child join
  its parent's page. A topic or child whose decision gave it a new title keeps its raw name as
  an alias, so search still finds it by the old name, and `wiki_subjects.name` keeps that raw
  name beside the shown title. The budget keeps the highest-prior pages. Each page over the
  budget becomes a glossary entry under the nearest page and adds no memories to it. When no
  kept page is near enough, it becomes hidden.
- **Result.** `SleepResult.Wiki.curated` is the number of distinct candidates sent to the model
  in this run. When curation stops early, `stopped` is `model-unavailable`, `invalid-curation`
  or `woke`, unless the article loop then stops for a reason of its own. A first run with no
  model therefore reports 0 pages and `model-unavailable`. `POST /wiki/build` reports both in
  its task result.

### Outline

The model input is, for each page subject: id, title, kind, support, up to 5 aliases, its
related pages (its centroid neighbours), and a sample of up to 200 characters from its most
recent memory. Output is JSON:
`{"sections":[{"title":"…","subjects":["id",…],"sections":[…]}]}`.
`OutlineValidator` limits titles to 80 characters with no newline, allows a depth of at most 2,
drops unknown ids and duplicates (the first placement wins), and drops empty sections. Unplaced
ids go to "Other topics". If the JSON does not parse or fewer than 50% of ids are placed, the
outline is rejected, and the previous outline is kept or the fallback is used. The fallback is
a single section, "Topics", with every page by prior. `OutlineFallback` is gone. Entries
inside the outline are ordered by prior. The page view's "related pages" still uses shared
memories, not centroid neighbours.

### Evidence and articles

The evidence order is: direct memories, newest stated first; then recall-only memories; then
past values, at most 2 per fact group. The model sees each item's ref, type, origin, content and
validity dates only; an article stores the same, plus the memory id. Items are dropped from the end until the prompt fits
`inputTokens` (default 12000). The output cap is `outputTokens` (default 3000).

The prompt is `wiki-article.txt`. It starts with a lead of 1–3 sentences with no heading. The
optional `##` sections are Details, Decisions and rationale, Pitfalls, History and Related; a
section with no evidence is left out. The Home prompt is `wiki-home.txt`: one `##` section per
top-level outline section, listing its pages as a link, one sentence taken from the page's evidence item and that
item's citation. Each page reaches the prompt with the ref of its own item, because a small model given only
titles summarised them without citing anything and the article was rejected. The validator rewrites citations
written as `[^E2, ^E4]` or `[[E2]]` as footnote references, counts a list item together with its nested items,
and does not count a lead-in line ending in a colon or a block of page links alone as an uncited claim.

### Storage (V19)

V19 drops every `wiki_*` table, index, virtual table and trigger from V2, V3, V4 and V18. It
creates:

- `wiki_subjects`
- `wiki_subject_memories`
- `wiki_outline`
- `wiki_articles`, with the V18 provenance columns
- `wiki_article_citations`
- `wiki_fts`

and a trigger `wiki_forget` on `memories.forgotten` going from 0 to 1. A subject keeps only its
newest article; the articles of vanished subjects are dropped when subjects are replaced, and an
unchanged subject set is not rewritten.

V22 recreates `wiki_subjects` with the raw resolved `name` beside the shown `title`, and with
`prior`, `places` and `share`, and adds `wiki_curation` for the stored decisions.

### REST (`/v1/profiles/{name}/wiki`)

| Method | Path | Purpose |
|---|---|---|
| GET | `` | Outline with page cards and the Home card |
| GET | `/status` | Counts, last resolution, outline source, pages being written |
| GET | `/pages/{id}` | Article Markdown, citations, aliases, glossary, related, parent |
| POST | `/pages/{id}/write` | Write or rewrite one page as a task (optional `use`); 409 `not_a_page` or `no_outline` |
| POST | `/build` | Run the wiki stage now as a task (optional `articles` limit; optional `force` re-asks every curation candidate and regenerates the outline) |
| GET | `/search?q=&limit=` | Subjects by title or alias, plus subjects of matching memories |
| GET | `/curation` | Every curation candidate with its decision, reason and resulting state; no entries when the wiki is off for the profile |

The console's wiki page has a "Why these topics?" toggle, shown while the wiki is on, that opens
this list. Each entry carries the shown title and the raw `name`, the decision, and the result:
the stored `state` (`page`, `glossary` or `hidden`) with `parentId` and `parentTitle`, so a topic
pushed over the budget, or a merge or child whose chain ended undecided, shows what became of it.
An entry is `waiting` when it has no decision, or its decision is older than `recurateDays`, has
no time, or points at a subject that is no longer a candidate. Support growth and name changes
cannot be told from the stored, curated subjects, so those show as decided until the next run.

### Configuration (`pieria.wiki.*`)

| Key | Default | Per-profile |
|---|---|---|
| `enabled` | `false` | yes |
| `min-page-support` | `5` | yes |
| `max-pages` | `80` | yes |
| `curation-candidates` | `300` | no |
| `curation-batch` | `40` | no |
| `recurate-days` | `30` | no |
| `articles-per-run` | `20` | yes |
| `input-tokens` | `12000` | no |
| `output-tokens` | `3000` | no |
| `timeout-seconds` | `300` | no |
| `outline-drift` | `0.2` | no |
| `recall-limit` | `30` | no |

## Non-goals

- Editing articles by hand.
- Cross-profile wikis.
- Embedding entity names for alias merging. Lexical and co-occurrence merging come first; name
  embeddings are a follow-up if merge quality proves insufficient.
- Migrating v1 wiki rows.
