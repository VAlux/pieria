package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.api.response.TemporalValidity;
import jakarta.servlet.http.HttpServletRequest;
import dev.alvo.pieria.api.request.IngestRequest;
import dev.alvo.pieria.api.request.ProfileCreateRequest;
import dev.alvo.pieria.api.request.ProfileUpdateRequest;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.api.request.RecallRequest;
import dev.alvo.pieria.api.request.RememberRequest;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.ExportLineResponse;
import dev.alvo.pieria.api.response.GeneratedBy;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.api.response.ExportLineResponse.ExportAttention;
import dev.alvo.pieria.api.response.FactHistoryResponse;
import dev.alvo.pieria.api.response.IngestResponse;
import dev.alvo.pieria.api.response.MemoryListResponse;
import dev.alvo.pieria.api.response.MemoryResponse;
import dev.alvo.pieria.api.response.MemorySearchResponse;
import dev.alvo.pieria.api.response.ProfileStatsResponse;
import dev.alvo.pieria.api.response.ProfileStatsResponse.ProfileImpact;
import dev.alvo.pieria.api.response.ProfileStatsResponse.ProfileSpend;
import dev.alvo.pieria.api.response.ProfileStatsResponse.ProfileSpend.ModelSpend;
import dev.alvo.pieria.api.response.ProfileStatsResponse.ProfileSpend.TierSpend;
import dev.alvo.pieria.api.response.ProfileSummary;
import dev.alvo.pieria.api.response.RecallResponse;
import dev.alvo.pieria.api.response.RecallResponse.CodeEvidence;
import dev.alvo.pieria.api.response.RecallResponse.RecallDebug;
import dev.alvo.pieria.api.response.RecallResponse.RecallDebug.ChannelDiagnostic;
import dev.alvo.pieria.api.response.RecallResponse.RecallDebug.Provenance;
import dev.alvo.pieria.api.response.RecallResponse.RecallDebug.RerankDiagnostic;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.TaskSubmitResponse;
import dev.alvo.pieria.api.response.TopicKeyListResponse;
import dev.alvo.pieria.api.conversion.ConflictResponseConverter;
import dev.alvo.pieria.api.conversion.DependencyResponseConverter;
import dev.alvo.pieria.domain.ExportRow;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.memory.MemorySearchPage;
import dev.alvo.pieria.domain.memory.MemorySearchQuery;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.Message;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileCount;
import dev.alvo.pieria.domain.sleep.SleepStamp;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.ingestion.ChunkLedgerMode;
import dev.alvo.pieria.ingestion.IngestProgressListener;
import dev.alvo.pieria.ingestion.IngestionService;
import dev.alvo.pieria.ingestion.trace.TraceIngestionService;
import dev.alvo.pieria.importance.AttentionService;
import dev.alvo.pieria.ingestion.transcript.TranscriptParserRegistry;
import dev.alvo.pieria.profile.MemoryCursor;
import dev.alvo.pieria.profile.ProfileService;
import dev.alvo.pieria.profile.ProfileStatsService;
import dev.alvo.pieria.profile.ProfileStatsService.ProfileStatsView;
import dev.alvo.pieria.dispute.DisputeText;
import dev.alvo.pieria.freshness.DependencyText;
import dev.alvo.pieria.retrieval.RecallResult;
import dev.alvo.pieria.retrieval.RecallTimings;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.TemporalFact;
import dev.alvo.pieria.task.TaskRegistry;
import jakarta.validation.Valid;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * REST surface for a single profile. All paths are scoped to
 * {@code /v1/profiles/{name}}; the profile name is resolved to an internal id only inside the
 * services, never leaked back to the client.
 */
@RestController
@RequestMapping("/v1/profiles/{name}")
public class ProfileController {

  private static final String NDJSON = "application/x-ndjson";

  private final IngestionService ingestionService;
  private final TraceIngestionService traceIngestionService;
  private final RetrievalService retrievalService;
  private final ProfileService profileService;
  private final ProfileStatsService profileStatsService;
  private final ObjectMapper objectMapper;
  private final TaskRegistry tasks;
  private final Converter<Memory, MemoryResponse> memoryResponseConverter;
  private final Converter<ExportRow, ExportLineResponse> exportLineConverter;
  private final TranscriptParserRegistry transcriptParsers;
  private final AttentionService attentionService;
  private final UsageService usageService;

  public ProfileController(IngestionService ingestionService,
                           TraceIngestionService traceIngestionService,
                           RetrievalService retrievalService,
                           ProfileService profileService,
                           ProfileStatsService profileStatsService,
                           ObjectMapper objectMapper,
                           TaskRegistry tasks,
                           Converter<Memory, MemoryResponse> memoryResponseConverter,
                           Converter<ExportRow, ExportLineResponse> exportLineConverter,
                           TranscriptParserRegistry transcriptParsers,
                           AttentionService attentionService,
                           UsageService usageService) {
    this.ingestionService = ingestionService;
    this.traceIngestionService = traceIngestionService;
    this.retrievalService = retrievalService;
    this.profileService = profileService;
    this.profileStatsService = profileStatsService;
    this.objectMapper = objectMapper;
    this.tasks = tasks;
    this.memoryResponseConverter = memoryResponseConverter;
    this.exportLineConverter = exportLineConverter;
    this.transcriptParsers = transcriptParsers;
    this.attentionService = attentionService;
    this.usageService = usageService;
  }

  /**
   * Map inbound DTOs onto domain messages, stamping each with when it was spoken: the message's own
   * {@code timestamp} if present, else the request's {@code occurredAt}, else {@code null} (the
   * daemon's clock). This is what lets a replayed or back-filled transcript resolve its relative
   * dates against the conversation rather than the ingest.
   */
  private static List<Message> toMessages(IngestRequest request) {
    return request.messages().stream()
      .map(m -> new Message(null, request.sessionId(), m.role(), m.content(),
        m.timestamp() == null ? request.occurredAt() : m.timestamp()))
      .toList();
  }

  /**
   * Render fused recall candidates as a compact, injection-ready text block; empty string when none.
   */
  private static String renderContextBlock(String profile, List<RecallCandidate> candidates, List<Dispute.Notice> disputes,
                                           List<Dependency> dependencies) {
    if (candidates == null || candidates.isEmpty()) {
      return "";
    }
    StringBuilder block = new StringBuilder()
      .append("[pieria] Relevant prior context for profile \"").append(profile).append("\"\n")
      .append("(recalled memories — verify against current code before relying on them):\n");
    for (RecallCandidate candidate : candidates) {
      Memory memory = candidate.memory();
      block.append("- (").append(memory.type().wire()).append(") ");
      if (candidate.ownerProfile() != null) {
        block.append("[profile: ").append(candidate.ownerProfile()).append("] ");
      }
      MemoryOrigins.label(memory.payload())
        .ifPresent(label -> block.append('[').append(label).append("] "));
      block.append(oneLine(memory.content(), 200)).append('\n');
      // One warning per conflict, under the first memory it touches, even when both sides were recalled.
      for (Dispute.Notice notice : disputes) {
        if (memory.id() != null && memory.id().equals(notice.memoryIds().getFirst())) {
          block.append(DisputeText.line(notice.dispute(), memory.id())).append('\n');
        }
      }
      DependencyText.lines(DependencyText.affected(memory.id(), dependencies))
        .forEach(line -> block.append("  ").append(line).append('\n'));
    }
    return block.toString();
  }

  /**
   * Collapse whitespace to single spaces and truncate to {@code max} chars with an ellipsis.
   */
  private static String oneLine(String text, int max) {
    if (text == null) {
      return "";
    }
    String collapsed = text.strip().replaceAll("\\s+", " ");
    return collapsed.length() <= max ? collapsed : collapsed.substring(0, max - 1) + "…";
  }

  /**
   * The code-graph evidence lines as DTOs, or {@code null} (omitted from JSON) when there are none.
   */
  private static List<CodeEvidence> codeEvidence(RecallResult result) {
    if (result.graphEvidence().isEmpty()) {
      return null;
    }
    return result.graphEvidence().stream()
      .map(e -> new CodeEvidence(e.src(), e.srcPath(), e.relation(), e.dst(), e.dstPath(), e.confidence()))
      .toList();
  }

  private static RecallResponse.Timings timings(RecallTimings t) {
    return t == null ? null : new RecallResponse.Timings(t.retrieveMs(), t.rerankMs(), t.synthesizeMs(), t.totalMs(),
      t.analysisMs(), t.embeddingMs(), t.channelsMs(), t.fusionMs());
  }

  /** Splits the fused {@code rrf:a+b} provenance into channel names, in rank order. */
  private static List<RecallResponse.MemorySource> sources(RecallResult result) {
    List<RecallResponse.MemorySource> out = new ArrayList<>();
    for (int i = 0; i < result.candidates().size(); i++) {
      RecallCandidate candidate = result.candidates().get(i);
      String source = candidate.source() == null ? "" : candidate.source();
      String channels = source.startsWith("rrf:") ? source.substring(4) : source;
      out.add(new RecallResponse.MemorySource(candidate.memory().id(), i + 1,
        channels.isBlank() ? List.of() : List.of(channels.split("\\+")), candidate.ownerProfile()));
    }
    return out;
  }

  private static List<RecallResponse.ChannelSummary> channelSummaries(RecallResult result) {
    return result.channels().stream()
      .map(d -> new RecallResponse.ChannelSummary(d.channel().name().toLowerCase(Locale.ROOT), d.hits(), d.latencyMs(), d.failed()))
      .toList();
  }

  private static RecallDebug debugBlock(RecallResult result) {
    List<Provenance> candidates = result.candidates().stream()
      .map(candidate -> new Provenance(candidate.memory().id(), candidate.score(), candidate.source()))
      .toList();

    List<String> temporalFacts = result.temporalFacts().stream()
      .map(TemporalFact::render)
      .toList();

    List<ChannelDiagnostic> channels = result.diagnostics() == null ? List.of() : result.diagnostics().channels().stream()
      .map(d -> new ChannelDiagnostic(d.channel().name().toLowerCase(Locale.ROOT), d.latencyMs(), d.hits(), d.failed()))
      .toList();

    List<RerankDiagnostic> rerank = result.diagnostics() == null ? List.of() : result.diagnostics().rerank().stream()
      .map(d -> new RerankDiagnostic(d.stage(), d.input(), d.output(), d.dropped(), d.latencyMs(), d.fellBack()))
      .toList();

    List<RecallDebug.SelectionDecision> selection=result.diagnostics()==null?List.of():
      result.diagnostics().selection().stream()
        .map(d->new RecallDebug.SelectionDecision(d.id(),d.action(),d.reason(),d.evidenceIds()))
        .toList();
    return new RecallDebug(candidates, temporalFacts, channels, rerank, selection);
  }

  /**
   * Create a brand-new, empty profile named {@code name}. Idempotency is intentionally <em>not</em>
   * offered here: creating a profile that already exists is a {@code 409} conflict, so the caller
   * always learns whether it created the profile or hit an existing one.
   */
  @PutMapping
  @ResponseStatus(HttpStatus.CREATED)
  public ProfileSummary create(@PathVariable String name,
                               @RequestBody(required = false) ProfileCreateRequest request) {
    String parent = request == null ? null : request.parent();
    Profile profile = profileService.create(name, parent);
    return new ProfileSummary(profile.name(), profile.createdAt(), 0, 0, null, parent);
  }

  /**
   * Move a profile under another one, or to top level with {@code "parent": null}. Only recall
   * reads across the tree, so this never moves or copies memories. A {@code 404} for an unknown
   * profile or parent, a {@code 409} when the parent is the profile itself or one of its
   * descendants.
   */
  @PatchMapping
  public ProfileSummary update(@PathVariable String name, @RequestBody ProfileUpdateRequest request) {
    ProfileCount p = profileService.setParent(name, request.parent());
    return new ProfileSummary(p.profile().name(), p.profile().createdAt(), p.activeCount(), p.sessionCount(),
      p.lastMemoryAt(), p.parentName());
  }

  /**
   * Delete a profile and every memory it owns. Hard, irreversible physical delete (not the logical
   * supersession used by {@code forget}). A {@code 404} when there is no such profile.
   */
  @DeleteMapping
  public ResponseEntity<Void> delete(@PathVariable String name) {
    profileService.delete(name);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/ingest")
  public IngestResponse ingest(@PathVariable String name,
                               @Valid @RequestBody IngestRequest request) {
    List<Memory> stored = new ArrayList<>();

    if (!request.messages().isEmpty()) {
      stored.addAll(ingestionService.ingest(
        name, request.sessionId(), toMessages(request), request.extractionSamples()));
    }
    // Traces run their own deterministic path; a request may carry either list, or both.
    if (!request.traces().isEmpty()) {
      stored.addAll(traceIngestionService.ingest(name, request.sessionId(), request.traces()));
    }

    return IngestResponse.of(stored.stream().map(m -> this.memoryResponseConverter.convert(m).withAssertions(profileService.revisions(name, m.id()))).toList());
  }

  /**
   * Ingest a raw harness session transcript. The transcript is parsed server-side into conversation
   * messages by the {@link TranscriptParserRegistry} implementation for {@code harness} (default
   * {@code claude-code}), so harness hooks stay dependency-free and only need to POST the raw file.
   * An empty/unusable transcript yields an empty response rather than an error, so a fail-closed
   * hook never sees a non-2xx for an uneventful session. An unknown {@code harness} is a 400.
   *
   * <p>{@code partial} marks a routine end-of-turn capture, so the daemon may defer the trailing
   * chunk that is still growing. It defaults to false — a final capture — so an older CLI that does
   * not send it still gets everything extracted rather than silently losing a session tail.
   */
  @PostMapping(path = "/ingest/transcript", consumes = NDJSON)
  public IngestResponse ingestTranscript(@PathVariable String name,
                                         @RequestParam(name = "sessionId", required = false) String sessionId,
                                         @RequestParam(name = "harness", defaultValue = "claude-code") String harness,
                                         @RequestParam(name = "partial", defaultValue = "false") boolean partial,
                                         @RequestBody String transcript) {
    ParsedTranscript parsed = parseTranscript(sessionId, harness, transcript);
    List<Message> messages = parsed.messages();
    if (messages.isEmpty()) {
      return IngestResponse.of(List.of());
    }

    ChunkLedgerMode ledgerMode = partial ? ChunkLedgerMode.DEFER_TRAILING : ChunkLedgerMode.ENABLED;
    List<Memory> stored =
      ingestionService.ingest(name, parsed.sessionId(), messages, null, ledgerMode, IngestProgressListener.noop());

    return IngestResponse.of(stored.stream().map(m -> this.memoryResponseConverter.convert(m).withAssertions(profileService.revisions(name, m.id()))).toList());
  }

  /**
   * Background variant of {@link #ingestTranscript}: parse and validate the transcript while the
   * request is live, then hand extraction to the daemon task runner and acknowledge it immediately.
   * Lifecycle hooks use this for routine end-of-turn captures, whose full transcript will be posted
   * again on the next turn (and synchronously at the final boundary), so an interrupted daemon can
   * recover without making the harness wait for model extraction.
   */
  @PostMapping(path = "/ingest/transcript/async", consumes = NDJSON)
  @ResponseStatus(HttpStatus.ACCEPTED)
  public TaskSubmitResponse ingestTranscriptAsync(
    @PathVariable String name,
    @RequestParam(name = "sessionId", required = false) String sessionId,
    @RequestParam(name = "harness", defaultValue = "claude-code") String harness,
    @RequestParam(name = "partial", defaultValue = "false") boolean partial,
    @RequestBody String transcript
  ) {
    ParsedTranscript parsed = parseTranscript(sessionId, harness, transcript);
    ChunkLedgerMode ledgerMode = partial ? ChunkLedgerMode.DEFER_TRAILING : ChunkLedgerMode.ENABLED;
    UUID taskId = tasks.submitIngest("ingest-transcript", name, progress -> {
      var ingest = progress.lane("ingest");
      ingest.start();
      List<Memory> stored = parsed.messages().isEmpty()
        ? List.of()
        : ingestionService.ingest(name, parsed.sessionId(), parsed.messages(), null, ledgerMode, ingest);
      ingest.complete();
      return objectMapper.valueToTree(Map.of("count", stored.size()));
    });
    return new TaskSubmitResponse(taskId.toString());
  }

  /**
   * Async variant of {@link #ingest}: start extraction on a background task and return its id
   * immediately so the client can poll {@code GET /v1/tasks/{taskId}} and render progress. The
   * terminal result carries the stored-memory {@code count}.
   */
  @PostMapping("/ingest/async")
  @ResponseStatus(HttpStatus.ACCEPTED)
  public TaskSubmitResponse ingestAsync(@PathVariable String name,
                                        @RequestParam(name = "label", required = false) String label,
                                        @Valid @RequestBody IngestRequest request) {
    List<Message> messages = toMessages(request);

    String kind = label == null || label.isBlank() ? "ingest" : label;
    UUID taskId = tasks.submitIngest(kind, name, progress -> {
      var ingest = progress.lane("ingest");
      ingest.start();
      List<Memory> stored =
        ingestionService.ingest(name, request.sessionId(), messages, request.extractionSamples(), ingest);
      ingest.complete();
      return objectMapper.valueToTree(Map.of("count", stored.size()));
    });

    return new TaskSubmitResponse(taskId.toString());
  }

  private ParsedTranscript parseTranscript(String sessionId, String harness, String transcript) {
    String resolvedSessionId = (sessionId == null || sessionId.isBlank())
      ? "session-" + UUID.randomUUID()
      : sessionId;
    List<Message> messages = transcriptParsers.forHarness(harness).parse(transcript, resolvedSessionId);
    return new ParsedTranscript(resolvedSessionId, messages);
  }

  @PostMapping("/memories")
  @ResponseStatus(HttpStatus.CREATED)
  public MemoryResponse remember(@PathVariable String name,
                                 @Valid @RequestBody RememberRequest request) {
    MemoryType type = MemoryType.fromWire(request.type());
    Memory memory = Memory.of(type, request.content(), request.sessionId(),
      request.topicKey(), request.payload()).withValidity(
        request.validFrom() == null ? null : TemporalSnapshot.parse(request.validFrom()),
        request.validTo() == null ? null : TemporalSnapshot.parse(request.validTo()), null);
    Memory stored = ingestionService.remember(name, memory, Boolean.TRUE.equals(request.checkConflicts()));
    return this.memoryResponseConverter.convert(stored).withValidity(profileService.validity(stored.id(), null)).withAssertions(profileService.revisions(name, stored.id()));
  }

  @GetMapping("/memories/{id}/revisions")
  public List<RevisionResponse> revisions(@PathVariable String name, @PathVariable String id) {
    return profileService.revisions(name, id);
  }

  @GetMapping("/memories/{id}/history")
  public FactHistoryResponse factHistory(@PathVariable String name, @PathVariable String id,
      @RequestParam(name = "asOf", required = false) String asOf,
      @RequestParam(name = "knownAsOf", required = false) String knownAsOf) {
    return profileService.factHistory(name, id, asOf, knownAsOf);
  }

  @PostMapping("/memories/{id}/revisions")
  public RevisionResponse revise(@PathVariable String name, @PathVariable String id,
      @Valid @RequestBody RevisionRequest request) {
    return profileService.revise(name, id, request);
  }

  @PostMapping("/recall")
  public RecallResponse recall(@PathVariable String name, @Valid @RequestBody RecallRequest request) {
    int limit = request.limit() == null ? 10 : request.limit();
    boolean debug = Boolean.TRUE.equals(request.debug());
    RecallResult result = retrievalService.recall(name, request.query(), limit, debug, request.mode(), false, request.asOf(), request.knownAsOf(),
      SourceFilter.of(request.includeSources(), request.excludeSources()));

    Map<String, SleepStamp> stamps = profileService.recallSleepStamps(name, result.candidates());
    List<MemoryResponse> memories = result.candidates().stream()
      .map(candidate -> {
        MemoryResponse memory = this.memoryResponseConverter.convert(candidate.memory())
          .withValidity(profileService.validity(candidate.memory().id(), result.snapshot()))
          .withProfile(candidate.ownerProfile());
        SleepStamp stamp = stamps.get(candidate.memory().id());
        return stamp == null ? memory : memory.withSleep(stamp.sleptAt(), stamp.runId());
      })
      .toList();

    return new RecallResponse(result.answer(), memories, codeEvidence(result), debug ? debugBlock(result) : null,
      result.snapshot() == null ? null : new RecallResponse.TemporalContext(result.snapshot().asOf(), result.snapshot().knownAsOf(),
        result.snapshot().sequence(), DependencyText.limitations(result.snapshot(), result.dependencies())),
      timings(result.timings()), sources(result), channelSummaries(result), answeredBy(result),
      ConflictResponseConverter.notices(result.disputes(), notice -> owner(result, notice.memoryIds(), name)),
      DependencyResponseConverter.affected(result.dependencies(), d -> owner(result, List.of(d.claim().memoryId()), name)));
  }

  /** The profile owning a notice: that of any memory in {@code memoryIds}, which is named only when the recall read a subtree. */
  private static String owner(RecallResult result, List<String> memoryIds, String requested) {
    return result.candidates().stream().filter(c -> memoryIds.contains(c.memory().id()))
      .map(RecallCandidate::ownerProfile).filter(Objects::nonNull).findFirst().orElse(requested);
  }

  /**
   * Content-negotiated companion to {@link #recall}: returns a compact, injection-ready text block
   * (one line per memory) instead of JSON, for the auto-recall hooks that pipe stdout straight into a
   * Claude Code session. Always runs the {@link RecallMode#EVIDENCE} tier (deterministic analysis, no
   * synthesis) regardless of the request's {@code mode}/{@code fast} — there is no answer to synthesize
   * when the caller only wants the memories — and excludes code-indexer memories from the injected
   * block. Returns {@code 204 No Content} when nothing was recalled so the hook injects nothing.
   */
  private static GeneratedBy answeredBy(RecallResult result) {
    ServedBy served = result.answeredBy();
    return served == null ? null : served.toGeneratedBy();
  }

  @PostMapping(value = "/recall", produces = MediaType.TEXT_PLAIN_VALUE)
  public ResponseEntity<String> recallContext(@PathVariable String name,
                                              @Valid @RequestBody RecallRequest request) {
    int limit = request.limit() == null ? 10 : request.limit();
    RecallResult result = retrievalService.recall(name, request.query(), limit, false, RecallMode.EVIDENCE, true, request.asOf(), request.knownAsOf(),
      SourceFilter.of(request.includeSources(), request.excludeSources()));

    String block = renderContextBlock(name, result.candidates(), result.disputes(), result.dependencies());
    return block.isEmpty() ? ResponseEntity.noContent().build() : ResponseEntity.ok(block);
  }

  @GetMapping("/stats")
  public ProfileStatsResponse stats(@PathVariable String name) {
    ProfileStatsView s = profileStatsService.stats(name);

    ProfileImpact impact = new ProfileImpact(
      s.impact().recallCount(),
      s.impact().tokensSaved(),
      s.impact().tokensIngested(),
      s.impact().tokensStored(),
      s.impact().contextWindowTokens(),
      s.impact().pricePerMillionTokens());

    ProfileSpend spend = s.spend() == null ? null : new ProfileSpend(
      s.spend().tiers().stream()
        .map(t -> new TierSpend(t.tier(), t.calls(), t.promptTokens(), t.completionTokens(), t.cost(),
          t.models().stream()
            .map(m -> new ModelSpend(m.role(), m.provider(), m.model(), m.calls(), m.promptTokens(),
              m.completionTokens(), m.cost()))
            .toList()))
        .toList(),
      s.spend().totalPrompt(),
      s.spend().totalCompletion(),
      s.spend().totalCost(),
      s.spend().costAvailable());

    return new ProfileStatsResponse(
      s.name(), s.createdAt(), s.totalActive(), s.byType(), s.superseded(), s.sessions(),
      s.firstMemoryAt(), s.lastMemoryAt(), s.backlog(), impact, spend, s.parent(), s.subProfiles(), s.subtreeActive());
  }

  @GetMapping("/memories")
  public MemoryListResponse list(@PathVariable String name,
                                 @RequestParam(name = "type", required = false) String type,
                                 @RequestParam(name = "session", required = false) String session,
                                 @RequestParam(name = "includeSuperseded", defaultValue = "false") boolean includeSuperseded) {
    MemoryType typeFilter = type == null ? null : MemoryType.fromWire(type);
    List<Memory> memories = profileService.list(name, typeFilter, session, includeSuperseded);
    // Keep the collection endpoint lightweight. Temporal history is potentially much larger than
    // the memory itself and is loaded only when the caller opens /memories/{id}/history.
    return new MemoryListResponse(withSleep(name, memories.stream().map(this.memoryResponseConverter::convert).toList()));
  }

  @GetMapping("/memories/search")
  public MemorySearchResponse search(@PathVariable String name,
                                     @RequestParam(name = "q", required = false) String q,
                                     @RequestParam(name = "type", required = false) String type,
                                     @RequestParam(name = "session", required = false) String session,
                                     @RequestParam(name = "sort", defaultValue = "newest") String sort,
                                     @RequestParam(name = "limit", defaultValue = "50") int limit,
                                     @RequestParam(name = "cursor", required = false) String cursor,
                                     @RequestParam(name = "includeSuperseded", defaultValue = "false") boolean includeSuperseded,
                                     @RequestParam(name = "groupToolCalls", defaultValue = "false") boolean groupToolCalls) {
    if (!sort.equals("newest") && !sort.equals("oldest")) {
      throw new IllegalArgumentException("sort must be newest or oldest");
    }
    MemorySearchQuery query = new MemorySearchQuery(q, type == null || type.isBlank() ? null : MemoryType.fromWire(type),
      session == null || session.isBlank() ? null : session, sort.equals("newest"), limit, MemoryCursor.decode(cursor),
      includeSuperseded, groupToolCalls);
    MemorySearchPage page = profileService.search(name, query);
    List<MemoryResponse> memories = withSleep(name, page.entries().stream()
      .filter(entry -> entry.memory() != null)
      .map(entry -> memoryResponseConverter.convert(entry.memory()))
      .toList());
    Iterator<MemoryResponse> stamped = memories.iterator();
    return new MemorySearchResponse(page.entries().stream()
      .map(entry -> entry.memory() != null
        ? new MemorySearchResponse.Item("memory", stamped.next(), null)
        : new MemorySearchResponse.Item("tool-calls", null, new MemorySearchResponse.ToolCallGroup(entry.group().sessionId(),
          entry.group().count(), entry.group().tools(), entry.group().firstAt(), entry.group().lastAt())))
      .toList(), MemoryCursor.encode(page.next()), page.typeCounts(), page.total());
  }

  @GetMapping("/memories/{id}")
  public MemoryResponse memory(@PathVariable String name, @PathVariable String id, HttpServletRequest http) {
    Memory memory = profileService.get(name, id);
    var validity = profileService.validity(memory.id(), null);
    usageService.viewed(name, ContextController.client(http), memory.id(), validity.stream().map(TemporalValidity::revisionId).toList());
    return withSleep(name, List.of(memoryResponseConverter.convert(memory)
      .withValidity(validity)
      .withAssertions(profileService.revisions(name, memory.id())))).getFirst();
  }

  /** The memories stamped with when they last slept, from one lookup for the whole list. */
  private List<MemoryResponse> withSleep(String name, List<MemoryResponse> memories) {
    Map<String, SleepStamp> stamps = profileService.sleepStamps(name, memories.stream().map(MemoryResponse::id).toList());
    return memories.stream().map(memory -> {
      SleepStamp stamp = stamps.get(memory.id());
      return stamp == null ? memory : memory.withSleep(stamp.sleptAt(), stamp.runId());
    }).toList();
  }

  @GetMapping("/topic-keys")
  public TopicKeyListResponse topicKeys(@PathVariable String name,
                                        @RequestParam(name = "q", defaultValue = "") String q,
                                        @RequestParam(name = "type", required = false) String type,
                                        @RequestParam(name = "limit", defaultValue = "20") int limit,
                                        @RequestParam(name = "includeSystem", defaultValue = "false") boolean includeSystem) {
    MemoryType typeFilter = type == null || type.isBlank() ? null : MemoryType.fromWire(type);
    return new TopicKeyListResponse(profileService.topicKeys(name, q, typeFilter, includeSystem, limit).stream()
      .map(entry -> new TopicKeyListResponse.TopicKey(entry.topicKey(), entry.memory().type().wire(), entry.memory().id(),
        entry.memory().content(), entry.memory().createdAt()))
      .toList());
  }

  @DeleteMapping("/memories/{id}")
  public ResponseEntity<Void> forget(@PathVariable String name, @PathVariable String id) {
    profileService.forget(name, id);
    return ResponseEntity.noContent().build();
  }

  @GetMapping(value = "/export", produces = NDJSON)
  public ResponseEntity<String> export(@PathVariable String name) {
    List<ExportRow> rows = profileService.export(name);
    StringBuilder body = new StringBuilder();
    List<String> ids = rows.stream().map(row -> row.memory().id()).toList();
    Map<String, SleepStamp> stamps = profileService.sleepStamps(name, ids);
    Map<String, ExportAttention> judgements = attentionService.exportAttention(name, ids);

    rows.forEach(row -> {
      ExportLineResponse line = exportLineConverter.convert(row).withRevisions(profileService.revisions(name, row.memory().id())).withValidityHistory(profileService.validityHistory(name, row.memory().id()));
      SleepStamp stamp = stamps.get(row.memory().id());
      ExportAttention judgement = judgements.get(row.memory().id());
      if (judgement != null) {
        line = line.withAttention(judgement);
      }
      body.append(writeLine(stamp == null ? line : line.withSleep(stamp.sleptAt().toString(), stamp.runId()))).append('\n');
    });

    return ResponseEntity.ok()
      .contentType(MediaType.parseMediaType(NDJSON))
      .body(body.toString());
  }

  private String writeLine(ExportLineResponse line) {
    try {
      return objectMapper.writeValueAsString(line);
    } catch (tools.jackson.core.JacksonException e) {
      throw new IllegalStateException("failed to serialize export row", e);
    }
  }

  private record ParsedTranscript(String sessionId, List<Message> messages) {
  }
}
