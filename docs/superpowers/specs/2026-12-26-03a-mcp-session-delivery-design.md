# Session delivery for MCP agents

Design proposal 03a, a follow-up to [03](2026-12-25-03-session-delivery-design.md) · 2026-12-26 · [Series and shared rules](../../roadmap/context-and-knowledge-quality.md)

**On hold** since 2026-12-28: the [check before building](#result-of-the-check-2026-12-28) didn't show a clear saving,
and real usage hasn't been measured yet.

Builds on [session delivery](../../roadmap/shipped/session-delivery.md). Doesn't need designs 04–09.
Covers explicit MCP `context` calls only. Pushing context to an agent stays in [09](2026-12-25-09-file-context-design.md).

## User outcome

A Claude Code session calls MCP `context` about curation and later about the outline. The second
answer spends its budget on new evidence. After compaction everything is offered again. If the agent
lost text in a way nobody could detect, the answer itself says how to get it back.

## The two missing facts

[03](2026-12-25-03-session-delivery-design.md) left MCP stateless because the gateway knows neither which
context window is asking nor whether a result arrived. The harness knows both, and its hooks can say so.
From the [Claude Code](https://code.claude.com/docs/en/hooks) and [Codex](https://learn.chatgpt.com/docs/hooks)
hook documentation, read on 2026-12-26:

| Needed | Claude Code | Codex |
|---|---|---|
| Notice of a lost window | `SessionStart` with `compact`, `clear`, `resume` or `fork`; `PreCompact` | The same events |
| Add the window to an MCP call | `PreToolUse` returns `updatedInput` | The same, but only together with `permissionDecision: "allow"` |
| Tell a subagent from its parent | `agent_id` in the tool event | Not documented for tool events; subagents report the parent's `session_id` |
| Proof that a result arrived | `PostToolUse`, with the call's `tool_use_id` | `PostToolUse` exists; not examined further |

The model never sees, chooses or repeats a window id. A model can't know that it was compacted, and a
summary could carry an old id into the new window.

**First release: Claude Code's main conversation.** Codex would suppress evidence for a subagent because
its parent had seen it, and its `allow` would skip the person's approval prompt. It keeps complete answers
until both are resolved. So do OpenCode and every client without the hooks.

## Flow

1. **Open or rotate.** `SessionStart` (every source) and `PreCompact` write a new random generation for the
   session to a small file under the CLI's app-data directory. This comes before any daemon call or other
   hook work, so a stopped daemon can't prevent it. Two events rotate because one may fail. Rotating
   too often only repeats evidence.
2. **Mark the call.** `PreToolUse`, matched to Pieria's `context` tool only, adds a `window` argument with
   the session, generation and `tool_use_id`. It keeps every other argument, returns no permission
   decision and makes no network call. It removes a `window` the model wrote itself. If `agent_id` is set, or
   there is no generation on file, the call goes out without one.
3. **Ask.** The gateway checks that the generation is still the one on file, then sends `delivery: "unseen"`
   with the session, generation and [worktree](../../../modules/shared/src/main/java/dev/alvo/pieria/mapping/Worktree.java).
   Otherwise it sends today's request. It saves the returned `deliveryId` under the `tool_use_id`.
4. **Confirm.** `PostToolUse` looks up its `tool_use_id` and acknowledges. The daemon binds a receipt to
   profile and client, so the hook uses the profile and client identity saved with it. A failed or
   cancelled call has no confirmation, and its claim lapses after 30 seconds.

Writing to standard output is not used as proof. The write also succeeds for a call the person
cancelled, whose result the model never reads.

## When the loss can't be detected

Rewinding a conversation removes delivered text, and no hook is documented for a rewind while the agent
is idle. A hook can also be disabled or fail. So an answer that leaves something out must say so:

```text
[own · cA7] Writing can proceed with the decisions already saved.
3 already sent to this conversation · all=true repeats them
```

- `all` is an optional argument that turns suppression off for one call.
- The daemon returns the count as `seen`. It counts only evidence that is visible to this read now, so a
  forgotten or filtered memory doesn't show.
- The line is part of the measured text and the token budget. When only the line would remain, it is the
  whole answer, in place of today's empty text.
- `memory_get` keeps working for every handle.

This is the main safeguard. The hooks make suppression accurate, and this line makes a mistake recoverable.

## Limits on what is confirmed

- Claude Code saves an MCP result over 50,000 characters to a file and shows the model a reference. The
  gateway releases the claim for a longer answer instead of saving its receipt.
- In auto mode, a call whose arguments a hook changed may be denied and has to be repeated. `PreToolUse`
  therefore leaves the call alone when `permission_mode` is `auto`, until a fixture shows it isn't denied.
- Receipts on file expire with the 30-second claim. Session files unused for 24 hours are deleted.
  The files hold ids only, never a query or evidence.

## Opt-in and cost

Off by default. `pieria harness install claude-code --unseen-context` adds the `PreToolUse` hook and starts
the gateway with the two extra arguments. Without it the tool schema and the hooks stay exactly as they
are. Uninstall removes only what was added.

The arguments cost tokens on every request of an enabled session, and each `context` call starts one more
short process. That pays off only if sessions repeat evidence often enough.

## Decide before building

Replay recorded multi-turn sessions through the shipped `POST /context`, once with `all` and once with
`unseen`. Compare the repeated tokens saved with the added schema tokens per session. Stop if the saving
doesn't clearly exceed the cost. This needs a small script, not all of [05](2026-12-25-05-context-evaluation-design.md).

### Result of the check, 2026-12-28

Real sessions were not replayed. The machine used for this check doesn't run Pieria, so its session files hold no
Pieria calls, which says nothing about real use. As a stand-in, the facts that come with LoCoMo were stored as memories, and
`context` was asked four questions per window with the default settings. Questions were either about the same
dialogue session (related) or picked at random. There were 80 windows of each kind, with full-text search only.

| Four questions in one window | Related | Random |
|---|---|---|
| Tokens per complete answer | 297 | 303 |
| Repeated tokens | 17.9% (213 per window) | 8.9% (108 per window) |
| Required evidence held, complete and unseen answers | 46.3%, 46.3% | 50.1%, 50.1% |

- **The saving is small and depends on use.** The two arguments cost 31 tokens in every request. In a
  24-request session, the median of the 22 recorded Claude Code sessions that have model requests, four evenly spaced
  related questions save roughly twice what the arguments cost. Four unrelated ones cost slightly more
  than they save, and a session with fewer calls loses.
- **Leaving evidence out brought in nothing new.** Results were identical at 500, 1,500 and 4,000 tokens, because
  the budget never filled. Each search channel returns at most 10 candidates (`channel-limit`), and suppression
  happens after that. Long memories and documents can still fill a budget; these short facts can't.
- **Not covered:** vector search, which adds candidates, and real agent sessions.

Next, count `recall` and `context` calls per session on a machine that runs Pieria all the time. Take this up again
if several calls per window are common.

### After the ranking fix

The empty budget is fixed: an unseen request now makes each channel return as many extra candidates as the window
already holds. The same questions on the first four LoCoMo conversations, 32 windows of each kind, budget 1,500:

| | Complete | Unseen, fixed |
|---|---|---|
| Related: evidence held, tokens per answer | 48.0%, 291 | 59.7%, 720 |
| Random: evidence held, tokens per answer | 54.1%, 296 | 60.7%, 774 |

Nothing is repeated, and the extra evidence comes from longer answers. At a budget of 500, related questions hold
56.1% with 432 tokens. So unseen delivery now buys evidence, not shorter answers. This needs weighing again if
03a is taken up, because the saving calculated above no longer applies.

### Still to prove

Prove with a real Claude Code session, since the documentation doesn't settle them:

- `PreToolUse` and `PostToolUse` carry the same `tool_use_id` for one MCP call.
- `agent_id` is absent in the main conversation, including one started with `--agent`.
- `PostToolUse` doesn't run for a call cancelled while the tool is working.
- `SessionStart` with `compact` finishes before the next tool call.

If the first or second fails, don't ship. If the third or fourth fails, revise the flow first.

## Acceptance

- Two related questions in one conversation return different evidence. Compaction, `/clear`, resume and
  fork each offer everything again, with the daemon running and stopped.
- A subagent gets complete answers and leaves its parent's window unchanged.
- A cancelled call, a missing `PostToolUse`, a stale generation, a `window` written by the model and an
  oversized answer all lead to repeated evidence, never to missing evidence.
- After a rewind, the answer states how many pieces it left out, and `all=true` returns them.
- Every answer stays within its budget with the extra line, at exact fit and one token below.
- Without the option, tool schemas, hook output and answers are byte-identical to today's.
- CLI tests drive the real hook commands against a loopback stub. Gateway tests drive the real tool.

## Open questions

- Should suppression also be available to subagents once their compaction can be observed? Subagents do
  compact on their own, and the documentation names no hook that reports it.
- Is opt-in per harness enough, or should it also be per profile, as [09](2026-12-25-09-file-context-design.md) proposes?
