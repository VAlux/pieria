# M5 — Personal connectors

- **Status:** agreed with the owner; not yet designed
- **Depends on:**
  - [M2](m2-drop-in-ingestion.md): document store and citations;
  - [M4](m4-privacy-controls.md): per-space model policy, before email and messages.
- **Unblocks:** much better [M6](m6-install-for-everyone.md) and [M7](m7-pieria-agents.md)
- **Roadmap:** [README](README.md)

## Goal

The person connects their sources once (email, calendar, notes, messengers and work systems) and
their knowledge flows into the right spaces continuously, with no further effort.

## Why

"Connect all the external knowledge sources and have the knowledge substrate organized" is the
owner's description of a typical workflow. The harvester platform built for this exists:

- the protocol, the SDK and a conformance kit;
- scheduling, incremental runs and deletes;
- sign-in with a device code;
- a console Sources page.

What's missing is the sources a person's life runs on.

## What exists today

- **Platform:** [harvesters](shipped/harvesters.md) and the
  [harvester author guide](../HARVESTERS.md).
- **Bundled harvesters:** HTML crawler, Jira, Confluence and MS Teams
  ([`modules/harvesters/manifests/`](../../modules/harvesters/manifests/),
  [`BundledHarvesters`](../../modules/daemon/src/main/java/dev/alvo/pieria/harvest/BundledHarvesters.java)).
- **Earlier plan:** the first list of further sources was ordered for coding agents (GitHub and
  GitLab first, email last). This milestone reorders it for a person.

## Scope

Proposed order. Each connector is its own sub-plan and ships on its own.

1. **Notes folder or Obsidian vault**, watched. Cheapest: markdown onboarding already exists. This
   is also where Pieria hands the wiki to the person's own tools.
2. **Calendar**: ICS or CalDAV, Google and Outlook. The best source of `scheduled` dates for the
   Now screen ([M1](m1-now.md)).
3. **Email**: generic IMAP, plus Gmail and Outlook through device-code sign-in like Teams. Threads
   are items; newsletters and automated mail are filtered or marked low importance.
4. **Messengers**: Slack (same model as Teams), Telegram, and WhatsApp chat exports.
5. **Notes apps and documents**: Notion, Google Docs and Drive, Apple Notes export.

6. **Work systems**, after the personal ones: GitHub and GitLab, SharePoint and OneDrive (sharing
   Teams' sign-in), Linear and Azure DevOps, meeting transcripts, incident and support tools, and RSS or
   changelog feeds.

Across all of them:

- **Thread state for urgency.** Email and messenger connectors record whether the person has
  replied, so [M1](m1-now.md) can add "someone is waiting for your reply" (M1 design §8).
- **Which space each source feeds,** chosen when the source is added, defaulting to the space it
  was added from.
- **Sender closeness as an importance hint.** It's passed to the classifier as data, never as
  instructions.

## Out of scope

- Sending anything: replying to email, posting messages or creating calendar events. Pieria reads.
- Real-time push. Scheduled incremental runs are enough.

## Exit criteria

For each connector:

- it passes the harvester conformance kit;
- it runs incrementally and handles deletes;
- what it brings in reaches the Now screen within one run and the assessment delay;
- the owner uses it on their own account for a week.

## Builds on

- [`modules/harvester-sdk/`](../../modules/harvester-sdk/), [`modules/harvesters/`](../../modules/harvesters/)
- [`modules/daemon/src/main/java/dev/alvo/pieria/harvest/`](../../modules/daemon/src/main/java/dev/alvo/pieria/harvest/)
- [`console/src/features/sources/`](../../console/src/features/sources/)
- Earlier harvester plans in [`../superpowers/plans/`](../superpowers/plans/) (the Teams plan for
  device-code sign-in, the HTML plan for documents)

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Notes folder / Obsidian vault | not started | — |
| Calendar | not started | — |
| Email | not started | — |
| Messengers | not started | — |
| Notes apps and documents | not started | — |

## Carried over from shipped work

Gaps in the harvesters that already ship:

- **An end-to-end run on real data.** The manual check against a real Jira project and Teams tenant
  isn't recorded as done. It should also settle `retrieval.harvested-weight`, which is still 1.0
  because nobody has tuned it against a profile with harvested memories.
- **Pages that need JavaScript** aren't readable by the crawler.
- **Confluence comments, and attachments in Jira and Confluence,** aren't read.
- **Late edits in Teams.** Chat days older than `sinceDays` are never updated, and an edit in a chat
  silent for over a week is missed until someone writes there again.
- **Dropped links are read once.** Refresh a changed page, and watch folders and sites, building on
  [drop-in documents](shipped/drop-in-documents.md).

## Open questions

- **Calendar or email first after the notes vault?** Calendar is simpler and feeds Now directly.
  Email holds most of the knowledge.
- **Gmail and Outlook need an app registration** (a client id). Does Pieria ship one, or does each
  person register their own, as Teams requires today?
