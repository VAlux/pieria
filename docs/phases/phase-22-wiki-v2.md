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
  A subject becomes a page only with enough support: at least `minPageSupport` (default 5)
  distinct memories, and at most `maxPages` (default 200) pages ranked by centrality. Smaller
  subjects become glossary entries on a parent page or stay searchable only. Generic names and
  CLI flags never become subjects. `topic_key` plays no part in the structure.
- **Navigation is an outline written once per profile.** One big-slot call turns the page
  subjects into 3–12 sections, nested at most two deep. Java validates it: unknown ids are
  dropped, every page is placed exactly once, and leftovers go to "Other topics". It is
  regenerated only when the page set drifts more than `outlineDrift` (default 0.2, as
  page-set Jaccard below 0.8) from the page set the outline was generated for, which stays the
  baseline while smaller changes place new pages deterministically beside their most
  co-occurring page. With no model, a fallback outline by kind keeps the wiki navigable; the next
  refresh tries the model again. `POST /wiki/build?force=true` forces regeneration. The prompt
  holds the most central pages that fit `inputTokens`; reconciliation places the rest.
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
  `articlesPerRun` (default 20) stale or missing pages in descending centrality. A page whose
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

- `EntityStat(entityId, name, type, memoryIds)` for every entity with an edge to a visible,
  visible memory (own or from a switched-on outside source) that is not a cluster, task or trace memory;
- `ClusterStat(clusterId, title, synthesisId, memoryIds)` for active clusters.

1. **Filter.** Drop an entity whose normalized name is shorter than 3 characters, is
   numeric-only, starts with `-`, or is in `SubjectNames.STOP`:
   `data, path, paths, file, files, command, commands, value, values, name, names, user, users,
   random, type, types, item, items, list, result, results, output, input, option, options,
   thing, things, error, errors, default, example, examples, test, tests, method, function,
   class, field, parameter, parameters, argument, arguments`.
2. **Key.** Lowercase the name and split on non-letter, non-digit characters. Drop the stop
   words `the, a, an, of, in, for, on, to, and, with`. Singularize tokens longer than 3 that end
   in a single `s`. The key is the sorted, de-duplicated tokens joined by a space. A path-like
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
6. **Measures.** `support` is the number of distinct memories. `centrality` is
   `support * ln(1 + number of other subjects sharing at least one memory)`.
7. **State.** Subjects with at least `minPageSupport` memories, of kinds other than `code` or
   of kind `code` with at least 2×`minPageSupport`, become `page`, keeping the top `maxPages`
   by centrality (ties broken by id). Every other subject is `glossary` when a parent exists and
   `hidden` otherwise. The parent is the page subject holding the largest share of its memories
   (at least 0.5), or else a page subject whose key tokens strictly contain its own.
8. **Signature.** `Hash.hash128` of the sorted memory ids and the sorted synthesis ids of its
   attached clusters.

### Outline

The model input is, for each page subject: id, title, kind, support, up to 5 aliases, the 5
page subjects sharing the most memories, and a sample of up to 200 characters from its most
recent memory. Output is JSON:
`{"sections":[{"title":"…","subjects":["id",…],"sections":[…]}]}`.
`OutlineValidator` limits titles to 80 characters with no newline, allows a depth of at most 2,
drops unknown ids and duplicates (the first placement wins), and drops empty sections. Unplaced
ids go to "Other topics". If the JSON does not parse or fewer than 50% of ids are placed, the
outline is rejected, and the previous outline is kept or the fallback is used. The fallback has
sections Projects, Concepts, Tools, People, Topics (clusters), Code and Other, in that order,
taken from the canonical entity type.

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

### REST (`/v1/profiles/{name}/wiki`)

| Method | Path | Purpose |
|---|---|---|
| GET | `` | Outline with page cards and the Home card |
| GET | `/status` | Counts, last resolution, outline source, pages being written |
| GET | `/pages/{id}` | Article Markdown, citations, aliases, glossary, related, parent |
| POST | `/pages/{id}/write` | Write or rewrite one page as a task (optional `use`); 409 `not_a_page` or `no_outline` |
| POST | `/build` | Run the wiki stage now as a task (optional `articles` limit, optional `force`) |
| GET | `/search?q=&limit=` | Subjects by title or alias, plus subjects of matching memories |

### Configuration (`pieria.wiki.*`)

| Key | Default | Per-profile |
|---|---|---|
| `enabled` | `false` | yes |
| `min-page-support` | `5` | yes |
| `max-pages` | `200` | yes |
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
