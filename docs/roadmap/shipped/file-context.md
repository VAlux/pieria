# File context

- **Status:** shipped, December 2026
- **Supports:** [context and knowledge quality](../context-and-knowledge-quality.md) and the [developer pack](../m0-direction-and-groundwork.md)
- **Roadmap:** [README](../README.md)

## Goal

Give an agent the decisions that belong to a file when it opens or changes that file, and nothing when there are none.

## Why

A summary at the start of a session repeats the repository guide and costs tokens in every session. A decision helps
when its file becomes relevant.

## Decisions

- **Only a person ties a memory to a place.** A file or a symbol is a [dependency](knowledge-freshness.md). A folder is a
  link of its own, because a folder has no content that could change. A path that a memory merely mentions ties nothing.
- **Exact place first, then the nearest folder.** With `work`, a [remedy](trace-remedies.md) that fits comes between the
  two. Folders match by whole names. Ties go to the newest link.
- **A rename is suggested and never followed.** The link stays at the old path and is marked for review. A correction ends
  a folder link, as it ends a dependency.
- **A checkout is part of the path.** The same path in two scanned checkouts is two files. A lookup without
  `repositoryId` that matches in several is refused and names them.
- **Automatic text is off until a person switches it on,** for one checkout, one profile and one harness. That setting
  lies in the user's own configuration, so a checkout cannot switch itself on, pick a profile or name a daemon.
- **Automatic calls read less.** `mode: "file"` reads only the named profile, only its own memories and no outside source.
  It takes no question and calls no model. It considers at most 32 memories.
- **The hook never judges an edit.** It adds text after the tool call or says nothing. A shell command's files are never guessed.
- **Late text is dropped.** The hook has 200 ms from start to end. Its claim then lapses, and the text is offered again later.

## What shipped

- **`POST /context` with `paths`** (up to 20, relative to the repository), `repositoryId` and `mode`. `query` may be left
  out then. The pieces have the reason `linked_file` or `linked_folder`, count toward the budget and carry their
  conflict and review notices. Absolute paths, `..`, backslashes and control characters answer 400. The daemon matches
  text and opens no file.
- **Folder links:** `GET` and `POST /memories/{id}/folders`, `DELETE /folders/{id}`, stored in `folder_links` (V29). The folder must hold an
  indexed file. The console offers them under "Matters in" on a memory.
- **`GET /code/repositories`** lists the scanned checkouts with their ids.
- **`pieria context --path … --changed --repository <id>`.** `--changed` sends the names of tracked files that differ from the last commit,
  never their content. MCP `context` takes `paths` and `repository`.
- **`pieria file-context enable | disable | status`** for Claude Code. Enabling writes three hooks to the project's
  `.claude/settings.local.json`. `pieria harness uninstall claude-code` removes them too.
- **The hook** runs after `Read`, `Edit`, `Write`, `MultiEdit` and `NotebookEdit`. It sends a path only if the file really lies in the checkout
  once links are followed. It uses [session delivery](session-delivery.md), so a window gets each decision once. A
  compaction or a session start opens a new window. The text is at most 600 tokens and 6,000 bytes. A larger answer is given back, not cut.
- **[Evaluation](context-evaluation.md):** five scenarios for paths.

## Limits

- **Not measured yet:** how long the hook takes with the native CLI, how often it misses its 200 ms, and whether agents
  do better with it. The design's targets are a warm 95th percentile below 150 ms and less than 1% missed.
  `--timeout-ms` allows up to 5,000.
- Claude Code shows the text beside the tool's result, so it reaches the model before its *next* step. The first
  edit of a file that wasn't read before happens without it.
- Claude Code reports no compaction inside a subagent, so a subagent may not get a decision again after one.
- A linked worktree that was never scanned needs `--repository`. So does a daemon in Docker, which sees other paths.
- Codex and OpenCode have no automatic delivery, because the timing of their hooks isn't proven. Their agents can use the MCP tool with `paths`.

## Remaining work

The measurements above, and adapters for other harnesses, are on [M0](../m0-direction-and-groundwork.md).

## History

[Design](../../superpowers/specs/2026-12-25-09-file-context-design.md)
