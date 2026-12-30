# Harvesters: knowledge from outside sources

- **Status:** shipped, November 2026 (phase 16)
- **Supports:** [M5 Personal connectors](../m5-personal-connectors.md),
  [M2 Drop-in ingestion](../m2-drop-in-ingestion.md)
- **Roadmap:** [README](../README.md)

## Goal

Bring in knowledge from where people actually keep it, continuously, through plugins anyone can write.
Outside text never gets to steer an agent.

## Why

Memories came almost entirely from coding agents. Onboarding could read a page or a file once, but it
had no schedule, no way to notice edits and deletions, and no idea how far to trust what it read.

## Owner decisions

- Harvesters run as separate processes.
- The first four are an HTML crawler, Jira, Confluence and Microsoft Teams.
- Harvested memories are mixed into recall, labelled as untrusted.

## Decisions

**Trust**

- **Data, not direction.** A harvested memory is only ever a `fact` or an `event`. A web page can't
  become a standing instruction or a task.
- **Its keys stay its own** (`source:<id>:<key>`), and conflicts are looked for only inside one source.
  A ticket can't replace what the person said, and the person's statement doesn't silently retire a
  ticket's.
- **Every memory says where it came from.** `payload.origin` is the only record of it; labels and
  filters read from there.
- **Clusters and the wiki** use a source only while its `synthesis` switch is on, which is off by default
  for harvest sources
  ([design](../../superpowers/specs/2026-12-18-outside-content-in-clusters-and-wiki-design.md)).

**Order and safety**

- **Items are handled one at a time.** A saved cursor always means everything before it is stored, even
  when the run fails later.
- **An edit keeps history, a deletion doesn't.** An edit ends what the new version no longer says.
  Something deleted at the source is forgotten.
- **What the person corrected is theirs.** Neither an edit nor a deletion at the source removes it.
  When the source says something else, the person [decides](source-change-review.md).
- **A mass deletion is held back.** A sweep that would delete more than 20% of a source (at least two
  items), or all of it, waits for `source accept-sweep`. A revoked permission must not wipe a source.
- **Not sandboxed, and said so.** Installing is an explicit act that shows the network hosts and pins
  checksums, which are checked before every launch.

## What shipped

### Platform

- **The protocol:** one JSON request in, JSON lines out, in any language. The
  [author guide](../../HARVESTERS.md) is its reference, with an SDK, a conformance kit and a Python
  sample.
- **Runs** have a timeout, cancellation, limits on items and characters, back-off, and history. Only a
  sign-in error pauses a source. After a restart, an interrupted run is due at once.
- **Unchanged items cost nothing.** A thread that only grew has just its new part read.
- **An unreadable answer holds the cursor,** so that item is offered again.
- **Secrets** sit in a file only the user can read. They reach a harvester only through stdin, and no
  API, log or export returns them.
- **Two modes:** `full` extracts memories; `raw` only makes text searchable and calls no model, for
  high-volume chat.
- **A new source starts paused,** and `source run --dry-run` counts the work without calling a model.
- **Recall** can include or exclude sources, and `retrieval.harvested-weight` can demote harvested
  memories but never promote them.
- **Local requests only.** The daemon refuses a request whose `Host` or `Origin` names something else,
  because these routes install and run programs.
- **Surfaces:** `pieria harvester`, `pieria source`, and the console's Sources page, with forms built
  from the manifest. Installing stays in the CLI.

### The four harvesters

| Harvester | One item | Finds changes by | Finds deletions by |
|---|---|---|---|
| HTML crawler | a page, headings kept | re-checking every known page | a complete crawl |
| Jira | an issue with its comments | updates since the last window | a full id listing, daily by default |
| Confluence | a page | updates since the last window | a full id listing, daily by default |
| Microsoft Teams | a chat day, or a channel post with replies | modified time; channel delta | messages reported deleted |

**HTML crawler**

- One failed page, an unreadable `robots.txt`, or more pages than `maxPages` (at most 2,000) cancels
  that crawl's deletions.
- Private and loopback addresses are refused unless allowed, including after a redirect.

**Jira and Confluence**

- Windows overlap by ten minutes and are relative to the server's clock, because an absolute date is
  read in the account's own time zone.
- The whole window is listed before anything is loaded, so slow extraction can't shift the pages. A
  listing that comes back empty never deletes anything.
- An issue is known by its number, so moving it to another project isn't a deletion.
- Requests go only to `baseUrl`. Private addresses are allowed, because these servers often sit on an
  intranet.

**Microsoft Teams**

- Sign-in uses a device code (`source authorize`). Channel posts need `ChannelMessage.Read.All`, which an
  admin must approve. It is asked for only when channels are configured.
- Chat days older than `sinceDays` (at most 240) are no longer updated, and an edit in a chat silent for
  over a week is missed until someone writes there again.
- A chat the person left keeps its memories until the source is removed.
- Small replies such as "ok" and "thanks" are dropped.

## Out of scope

- A sandbox, a public registry, and automatic plugin updates.
- Pushed updates. Sources are polled.
- Writing back to a source.
- One source feeding several spaces.

## Open work

More sources, and the gaps in these four, are in
[M5](../m5-personal-connectors.md#carried-over-from-shipped-work).

## Built in

- [`harvest/`](../../../modules/daemon/src/main/java/dev/alvo/pieria/harvest/),
  [`modules/harvester-sdk/`](../../../modules/harvester-sdk/),
  [`modules/harvesters/`](../../../modules/harvesters/),
  [`harvest-examples/`](../../../harvest-examples/)

## Design

The plans record the reasoning step by step:
[origin-aware ingest](../../superpowers/plans/2026-11-08-harvester-origin-aware-ingest-recall.md),
[protocol and SDK](../../superpowers/plans/2026-11-09-harvester-protocol-sdk.md),
[daemon runtime](../../superpowers/plans/2026-11-09-harvester-daemon-runtime.md),
[CLI and REST](../../superpowers/plans/2026-11-09-harvester-cli-rest.md),
[HTML crawler](../../superpowers/plans/2026-11-10-harvester-html-crawler.md),
[Jira and Confluence](../../superpowers/plans/2026-11-14-harvester-jira-confluence.md),
[Teams](../../superpowers/plans/2026-11-15-harvester-teams.md),
[console Sources page](../../superpowers/plans/2026-11-15-console-sources.md),
[docs and Python sample](../../superpowers/plans/2026-11-15-harvester-docs-python-sample.md).
