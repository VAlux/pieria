package dev.alvo.pieria.mcp;

import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.request.RecallRequest;
import dev.alvo.pieria.api.request.RememberRequest;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.client.exception.DaemonHttpException;
import dev.alvo.pieria.client.exception.DaemonTimeoutException;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.execution.ToolCallResultConverter;

import java.util.function.Supplier;
import java.util.List;

/**
 * Model-facing MCP tools. Each tool forwards to the daemon's REST surface via
 * {@link ProfileClient}; the gateway itself holds no state. {@code ingest} is intentionally absent —
 * bulk ingestion is a harness hook, not a model tool, to keep the model's surface narrow.
 *
 * <p>The profile name defaults to the resolved profile (git remote / cwd / {@code PIERIA_PROFILE},
 * via {@code ProfileResolver}) but every tool accepts an optional {@code profile} override.
 *
 * <p>Daemon-down errors are caught and returned as a concise string so the model gets actionable
 * feedback instead of a stack trace.
 */
public class MemoryTools {

  /**
   * The tier this tool asks for when the model names none, or names one that does not parse.
   *
   * <p>Deliberately not {@code null}: a {@code null} mode would defer to the profile's configured
   * {@code retrieval.recall-mode}, which ships as {@code SYNTHESIZED}. That default is right for a
   * human who typed a recall and is waiting for prose, and wrong here — a model weighs a tool's
   * advertised cost against calling it at all, and a tool that opens with "tens of seconds" loses
   * that weighing. The tiers have different economics per caller, so the caller picks, not the
   * profile.
   */
  private static final RecallMode DEFAULT_TIER = RecallMode.EVIDENCE;

  private final ProfileClient client;
  private final String defaultProfile;

  public MemoryTools(ProfileClient client, String defaultProfile) {
    this.client = client;
    this.defaultProfile = defaultProfile;
  }

  /** Avoid an extra layer of quoting and escaping outside the measured text. */
  public static final class PlainText implements ToolCallResultConverter {
    @Override
    public String convert(Object result, java.lang.reflect.Type returnType) {
      return (String) result;
    }
  }

  /**
   * Always the complete answer, never {@code delivery: "unseen"}: this process is not told when the client's context
   * window is compacted, and a tool result has no confirmation that it arrived.
   */
  @Tool(name = "context", resultConverter = PlainText.class,
    description = """
      Get ranked evidence within a token budget. Use memory_get to expand a handle. When a command just failed, \
      pass it as 'command' with its 'failure' class: a fix that worked for exactly that failure then comes first. \
      Pass 'paths' to put first what people tied to those files and folders.""")
  public String context(
    @ToolParam(required = false, description = "What evidence to retrieve. Optional with paths") String query,
    @ToolParam(required = false, description = "o200k_base tokens, 1 to 16384, default 1500") Integer tokenBudget,
    @ToolParam(required = false, description = "Profile override") String profile,
    @ToolParam(required = false, description = "World time, ISO timestamp with offset") String asOf,
    @ToolParam(required = false, description = "Knowledge cutoff, ISO timestamp with offset") String knownAsOf,
    @ToolParam(required = false, description = "Only these source IDs") List<String> includeSources,
    @ToolParam(required = false, description = "Exclude these source IDs") List<String> excludeSources,
    @ToolParam(required = false, description = "The shell command that failed, as it was run. It is only read, never run") String command,
    @ToolParam(required = false, description = """
      What went wrong, for command: test.failed, compile.failed or dependency.unresolved. Leave out if none fits""") String failure,
    @ToolParam(required = false, description = "Module path, for command. Default: the module the command names") String module,
    @ToolParam(required = false, description = "More build tools or languages in use, for command") List<String> stack,
    @ToolParam(required = false, description = "Role of the work, for command, if traces declare one") String role,
    @ToolParam(required = false, description = "Up to 20 files or folders you work on, relative to the repository root") List<String> paths,
    @ToolParam(required = false, description = "For paths: the repository id, when an error asks for one") String repository) {
    // A model often fills an optional text argument with an empty string.
    String ran = blankToNull(command), failed = blankToNull(failure), in = blankToNull(module), as = blankToNull(role);
    if (ran == null && (failed != null || in != null || as != null || stack != null && !stack.isEmpty())) {
      return "failure, module, stack and role describe a command. Pass 'command' too, or leave them out.";
    }
    List<String> places = paths == null ? List.of() : paths.stream().filter(path -> blankToNull(path) != null).toList();
    if (blankToNull(query) == null && places.isEmpty()) return "Pass a 'query', 'paths' or both.";
    var work = ran == null ? null : ContextRequest.Work.of(ran, in, stack, failed, as);
    return guarded(() -> client.context(profile(profile), new ContextRequest(query, tokenBudget, asOf, knownAsOf,
      includeSources, excludeSources, null, null, null, null, null, work, null, places.isEmpty() ? null : blankToNull(repository),
      places.isEmpty() ? null : places, null)).text());
  }

  @Tool(name = "memory_get", resultConverter = PlainText.class,
    description = "Open a context handle in its original profile and snapshot within 15 minutes.")
  public String memoryGet(
    @ToolParam(description = "Opaque handle from context") String handle,
    @ToolParam(required = false, description = "o200k_base tokens, 1 to 16384, default 1500") Integer tokenBudget,
    @ToolParam(required = false, description = "Same profile override as context") String profile) {
    return guarded(() -> client.expandContext(profile(profile), new ContextRequest.Expand(handle, tokenBudget)).text());
  }

  @Tool(name = "recall", description = """
    Recall relevant memories — prior decisions, conventions, rejected approaches, and gotchas — \
    for a query. Fast by default (~1-3s, no model call), so call it whenever earlier context might \
    settle what you are about to decide: before planning a task, when you hit a choice, when you \
    are about to re-read files to rebuild context you may already have. Cheaper than being wrong \
    about a decision that was already made. Raise 'mode' only when you want a composed answer \
    rather than the memories themselves.""")
  public String recall(
    @ToolParam(description = "Natural-language query describing what you need context on") String query,
    @ToolParam(required = false, description = "Max memories to consider") Integer limit,
    @ToolParam(required = false, description = """
      Inference tier (default 'evidence'): 'evidence' is deterministic retrieval returning the raw \
      memories with no written answer (~1-3s) and is the right choice for nearly every call — you \
      can read the memories yourself; 'analyzed' adds model-driven query analysis and HyDE for \
      sharper retrieval, still raw memories (a few seconds), worth it when an evidence call missed \
      or the query is vague; 'synthesized' runs the full pipeline and composes a written answer \
      (tens of seconds), for questions that genuinely need one answer reconciled across many \
      memories.""") String mode,
    @ToolParam(required = false, description = "Profile name override") String profile,
    @ToolParam(required = false, description = "World-time ISO timestamp with offset") String asOf,
    @ToolParam(required = false, description = "Knowledge-cutoff ISO timestamp with offset; cannot be future") String knownAsOf,
    @ToolParam(required = false, description = "Only these harvest sources, by id") List<String> includeSources,
    @ToolParam(required = false, description = "Leave out these harvest sources, by id") List<String> excludeSources) {
    return guarded(() -> client.toJson(client.recall(profile(profile),
      new RecallRequest(query, limit, null, parseMode(mode), asOf, knownAsOf, includeSources, excludeSources))));
  }

  /** Lenient tier parse for the model-facing tool: blank or unrecognized values take the default. */
  private static RecallMode parseMode(String mode) {
    try {
      RecallMode parsed = RecallMode.fromWire(mode);
      return parsed == null ? DEFAULT_TIER : parsed;
    } catch (IllegalArgumentException unrecognized) {
      return DEFAULT_TIER;
    }
  }

  @Tool(name = "remember", description = """
    Store a single high-signal memory explicitly. Use this in the moment after settling \
    something non-obvious: a design decision, a constraint, a convention the user insists on, \
    or a notable event. Routine bulk capture of the conversation is handled automatically by \
    harness hooks, so reserve this for facts worth pinning on their own.""")
  public String remember(
    @ToolParam(description = """
      Memory type: 'fact' for design decisions and constraints, 'instruction' for conventions \
      or preferences the user insists on, 'event' for notable occurrences, 'task' for work \
      items (tasks are listable and searchable but not vector-indexed).""") String type,
    @ToolParam(description = "Memory content") String content,
    @ToolParam(required = false, description = "Session id") String sessionId,
    @ToolParam(required = false, description = """
      Stable key for keyed supersession (e.g. 'embedding-dimension'). When set, a new memory \
      with the same key replaces the prior value for that key instead of accumulating a \
      duplicate. Use it for facts whose value changes over time.""") String topicKey,
    @ToolParam(required = false, description = "Opaque payload string") String payload,
    @ToolParam(required = false, description = "Profile name override") String profile,
    @ToolParam(required = false, description = "Inclusive effective start, ISO timestamp with offset") String validFrom,
    @ToolParam(required = false, description = "Exclusive effective end, ISO timestamp with offset") String validTo,
    @ToolParam(required = false, description = "Check semantic conflicts (default false)") Boolean checkConflicts) {
    return guarded(() -> client.toJson(client.remember(
      profile(profile), new RememberRequest(type, content, sessionId, topicKey, payload, validFrom, validTo, checkConflicts))));
  }

  public String recall(String query, Integer limit, String mode, String profile) {
    return recall(query, limit, mode, profile, null, null, null, null);
  }

  public String remember(String type, String content, String sessionId, String topicKey, String payload, String profile) {
    return remember(type, content, sessionId, topicKey, payload, profile, null, null, false);
  }

  @Tool(name = "revise", description = "Correct assertion content or bounds, or invalidate at an instant. Requires the current revision ID from history.")
  public String revise(
    @ToolParam(description = "Memory ID") String id,
    @ToolParam(description = "Assertion ID") String assertionId,
    @ToolParam(description = "Expected current revision ID") String expectedRevisionId,
    @ToolParam(required = false, description = "Corrected content") String content,
    @ToolParam(required = false, description = "Corrected inclusive start timestamp") String validFrom,
    @ToolParam(required = false, description = "Corrected exclusive end timestamp") String validTo,
    @ToolParam(required = false, description = "Effective invalidation timestamp") String invalidateAt,
    @ToolParam(required = false, description = "Remove the asserted end bound") Boolean openEnded,
    @ToolParam(required = false, description = "Profile name override") String profile) {
    return guarded(() -> client.toJson(client.revise(profile(profile), id,
      new RevisionRequest(assertionId, expectedRevisionId, content, validFrom, validTo, invalidateAt, openEnded))));
  }

  @Tool(name = "revisions", description = "Read assertion revision history, including prior knowledge intervals.")
  public String revisions(@ToolParam(description = "Memory ID") String id,
      @ToolParam(required = false, description = "Profile name override") String profile) {
    return guarded(() -> client.toJson(client.revisions(profile(profile), id)));
  }

  @Tool(name = "list", description = """
    List stored memories, optionally filtered by type and session. Useful to audit or browse \
    what is remembered without paying for the full recall pipeline.""")
  public String list(
    @ToolParam(required = false, description = "Filter by memory type") String type,
    @ToolParam(required = false, description = "Filter by session id") String session,
    @ToolParam(required = false, description = "Profile name override") String profile) {
    return guarded(() -> client.toJson(client.memories(profile(profile), type, session)));
  }

  @Tool(name = "forget", description = """
    Forget (delete) a memory by its id. Keyed facts supersede automatically via topicKey, so \
    reserve this for explicitly removing a memory that is wrong or no longer wanted.""")
  public String forget(
    @ToolParam(description = "Memory id to forget") String id,
    @ToolParam(required = false, description = "Profile name override") String profile) {
    return guarded(() -> { client.forget(profile(profile), id); return "204 No Content"; });
  }

  private static String blankToNull(String text) {
    return text == null || text.isBlank() ? null : text;
  }

  private String profile(String override) {
    return (override != null && !override.isBlank()) ? override : defaultProfile;
  }

  /**
   * Translates a daemon-down failure into a concise tool error string instead of throwing.
   */
  private String guarded(Supplier<String> call) {
    try {
      return call.get();
    } catch (DaemonUnavailableException e) {
      return e.getMessage();
    } catch (DaemonTimeoutException e) {
      return e.getMessage();
    } catch (DaemonHttpException e) {
      return e.body().isBlank() ? e.getMessage() : e.body();
    }
  }
}
