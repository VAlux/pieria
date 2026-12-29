package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.code.CodeIndexingService;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.PieriaProperties.Retrieval;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.code.EdgeConfidence;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.domain.memory.Derivation;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.retrieval.RetrievalDiagnostics.ChannelDiagnostics;
import dev.alvo.pieria.retrieval.RetrievalDiagnostics.RerankDiagnostics;
import dev.alvo.pieria.retrieval.RetrievalDiagnostics.SelectionDecision;
import dev.alvo.pieria.retrieval.channel.CodeGraphChannel;
import dev.alvo.pieria.retrieval.channel.DirectVectorChannel;
import dev.alvo.pieria.retrieval.channel.ExactKeyChannel;
import dev.alvo.pieria.retrieval.channel.GraphChannel;
import dev.alvo.pieria.retrieval.channel.HydeVectorChannel;
import dev.alvo.pieria.retrieval.channel.MemoryFtsChannel;
import dev.alvo.pieria.retrieval.channel.MessageFtsChannel;
import dev.alvo.pieria.retrieval.channel.SymbolFtsChannel;
import dev.alvo.pieria.retrieval.model.GraphEvidence;
import dev.alvo.pieria.retrieval.model.QueryAnalysis;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.RetrievalCandidate;
import dev.alvo.pieria.retrieval.model.RetrievalChannelType;
import dev.alvo.pieria.retrieval.model.TemporalFact;
import dev.alvo.pieria.retrieval.rerank.ModelReranker;
import dev.alvo.pieria.retrieval.rerank.RerankInput;
import dev.alvo.pieria.retrieval.rerank.RerankOutcome;
import dev.alvo.pieria.retrieval.rerank.RerankSettings;
import dev.alvo.pieria.retrieval.rerank.SemanticRescorer;
import dev.alvo.pieria.storage.CodeIndexStore;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.TextSimilarity;
import dev.alvo.pieria.tools.Timed;
import dev.alvo.pieria.tools.Tokens;
import dev.alvo.pieria.tools.Vectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Analyzes the query (model with a deterministic fallback), embeds the
 * raw query and the HyDE statement, fans the five retrieval channels out across virtual threads,
 * fuses their results with weighted Reciprocal Rank Fusion, computes deterministic temporal facts,
 * and asks the large model to synthesize an answer.
 *
 * <p>Failure policy (step 6): query-analysis failure falls back to the deterministic
 * analyzer; embedding failure disables the vector channels; a critical channel (FTS / exact-key,
 * i.e. local storage) failing aborts the recall, while a best-effort vector channel failing or
 * timing out is logged and contributes nothing. Synthesis failure propagates (mapped to 503).
 */
@Service
public class RetrievalService {

  private static final Logger LOGGER = LoggerFactory.getLogger(RetrievalService.class);

  private final MemoryStore store;
  private final CodeIndexStore codeStore;
  private final ModelGateway modelGateway;
  private final DeterministicQueryAnalyzer fallbackAnalyzer;
  private final TemporalExtractor temporalExtractor;
  private final EffectiveConfigResolver configResolver;
  private final TraceProperties traceProperties;
  private final SemanticRescorer semanticRescorer = new SemanticRescorer();
  private final ModelReranker modelReranker;

  public RetrievalService(MemoryStore store,
                          ModelGateway modelGateway,
                          DeterministicQueryAnalyzer fallbackAnalyzer,
                          CodeIndexStore codeStore,
                          EffectiveConfigResolver configResolver,
                          TraceProperties traceProperties) {
    this.store = store;
    this.codeStore = codeStore;
    this.modelGateway = modelGateway;
    this.modelReranker = new ModelReranker(modelGateway);
    this.fallbackAnalyzer = fallbackAnalyzer;
    this.temporalExtractor = new TemporalExtractor();
    this.configResolver = configResolver;
    this.traceProperties = traceProperties;
  }

  private static Map<RetrievalChannelType, Double> getWeightsForRetrievalChannels(Retrieval config) {
    Map<RetrievalChannelType, Double> weights = new EnumMap<>(RetrievalChannelType.class);

    weights.put(RetrievalChannelType.EXACT_KEY, config.weightExactKey());
    weights.put(RetrievalChannelType.FTS_MEMORY, config.weightFtsMemory());
    weights.put(RetrievalChannelType.HYDE_VECTOR, config.weightHydeVector());
    weights.put(RetrievalChannelType.DIRECT_VECTOR, config.weightDirectVector());
    weights.put(RetrievalChannelType.FTS_MESSAGE, config.weightFtsMessage());
    weights.put(RetrievalChannelType.GRAPH, config.weightGraph());
    weights.put(RetrievalChannelType.SYMBOL_FTS, config.weightSymbolFts());
    weights.put(RetrievalChannelType.CODE_GRAPH, config.weightCodeGraph());

    return weights;
  }

  /**
   * Whether {@code memory} was derived by the code indexer (vs. a conversational memory), keyed off
   * the stable {@link CodeIndexingService#CODE_SESSION} session id every code-index memory carries.
   * Such memories are valuable for the code-graph channels but noise for prompt-context injection.
   */
  private static String originSourceId(Memory memory) {
    return MemoryOrigins.parse(memory.payload()).map(MemoryOrigin::sourceId).orElse(null);
  }

  private static boolean isCodeDerived(Memory memory) {
    return CodeIndexingService.CODE_SESSION.equals(memory.sessionId());
  }

  /**
   * The validity line for the temporal block, which synthesis treats as authoritative. A harvested
   * memory's source payload is third-party material, so it stays out of that block.
   */
  private static String validityFact(Memory memory, TemporalValidity v) {
    return originSourceId(memory) == null ? v.toString()
      : new TemporalValidity(v.assertionId(), v.revisionId(), v.validFrom(), v.validTo(), v.recordedFrom(),
        v.recordedTo(), v.statedAt(), v.sourceOccurrence(), v.factGroup(), null).toString();
  }

  private static int embeddingDimensions(float[] embedding) {
    return embedding == null ? 0 : embedding.length;
  }

  private static List<RetrievalChannelType> channelTypes(List<RetrievalChannel> channels) {
    return channels.stream().map(RetrievalChannel::type).toList();
  }

  private static Map<String, Long> sourceCounts(List<RecallCandidate> candidates) {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (RecallCandidate candidate : candidates) {
      counts.merge(candidate.source(), 1L, Long::sum);
    }
    return counts;
  }

  private Pipeline buildPipeline(Retrieval cfg) {
    ReciprocalRankFusion fusion =
      new ReciprocalRankFusion(cfg.rrfK(), getWeightsForRetrievalChannels(cfg),
        traceProperties.recallBoost(), cfg.harvestedWeight());

    // Wave 1: the primary channels run in a fixed fan-out order; fusion + tie-breaking make results
    // deterministic. The code SymbolFtsChannel joins wave 1 when enabled (weight > 0).
    List<RetrievalChannel> wave1 = new ArrayList<>(List.of(
      new ExactKeyChannel(store),
      new MemoryFtsChannel(store),
      new MessageFtsChannel(store),
      new DirectVectorChannel(store),
      new HydeVectorChannel(store)));
    if (cfg.weightSymbolFts() > 0.0) {
      wave1.add(new SymbolFtsChannel(store, codeStore));
    }

    // Wave 2: graph channels seeded from wave-1 hits. A weight of 0 disables a channel entirely
    // (no traversal, no fusion contribution).
    List<RetrievalChannel> wave2 = new ArrayList<>();
    if (cfg.weightGraph() > 0.0) {
      wave2.add(new GraphChannel(store, cfg.graphDepth(), cfg.graphFanout(), cfg.graphSeedLimit()));
    }
    if (cfg.weightCodeGraph() > 0.0) {
      wave2.add(new CodeGraphChannel(store, codeStore, cfg.codeGraphDepth(), cfg.codeGraphFanout(),
        cfg.codeGraphSeedLimit(), EdgeConfidence.fromWire(cfg.codeGraphMinConfidence())));
    }

    return new Pipeline(fusion, List.copyOf(wave1), List.copyOf(wave2),
      cfg.channelLimit(), cfg.channelTimeoutMs(), cfg.nearDuplicateThreshold(),
      cfg.semanticDuplicateThreshold(),
      new RerankSettings(cfg.rerankEnabled(), cfg.rerankSemanticWeight(), cfg.rerankModelEnabled(),
        cfg.rerankWindow(), cfg.rerankSnippetChars(), cfg.rerankTimeoutMs()));
  }

  /**
   * Run the full retrieval pipeline for {@code query} within the named profile and synthesize an
   * answer.
   *
   * @param debug when true, collect and return per-channel diagnostics
   */
  public RecallResult recall(String profileName, String query, int limit, boolean debug) {
    return recall(profileName, query, limit, debug, null, false);
  }

  /**
   * As {@link #recall(String, String, int, boolean)}, but {@code requestMode} selects the inference
   * tier (see {@link RecallMode}); {@code null} defers to the profile's configured default. Does not
   * exclude code-indexer memories.
   */
  public RecallResult recall(String profileName, String query, int limit, boolean debug, RecallMode requestMode) {
    return recall(profileName, query, limit, debug, requestMode, false);
  }

  /**
   * Run recall at the given inference tier. {@code requestMode} ({@link RecallMode}, {@code null} ⇒
   * the profile's configured default) governs how much of the model pipeline runs: {@code EVIDENCE}
   * uses deterministic query analysis and no synthesis (the direct-vector query embedding is then the
   * only model call, so it completes in ~1-3s and returns a {@code null} answer); {@code ANALYZED}
   * adds model query-analysis + HyDE but still no synthesis; {@code SYNTHESIZED} runs the full
   * pipeline including temporal facts and the large-model answer.
   *
   * <p>{@code excludeCodeDerived} drops code-indexer memories (see {@link #isCodeDerived}) from the
   * results; it is an injection-only concern (the text/plain context endpoint), independent of the
   * tier, so an {@code EVIDENCE} recall over JSON still surfaces code memories.
   *
   * <p>Recall against a profile that does not exist yet is not an error: it logs a warning and
   * returns an {@linkplain RecallResult#empty() empty result} (no answer, no candidates).
   */
  public RecallResult recall(String profileName,
                             String query,
                             int limit,
                             boolean debug,
                             RecallMode requestMode,
                             boolean excludeCodeDerived) {

    return recall(profileName, query, limit, debug, requestMode, excludeCodeDerived, null, null);
  }

  public RecallResult recall(String profileName, String query, int limit, boolean debug, RecallMode requestMode,
                             boolean excludeCodeDerived, String asOf, String knownAsOf) {
    return recall(profileName, query, limit, debug, requestMode, excludeCodeDerived, asOf, knownAsOf, SourceFilter.NONE);
  }

  /**
   * As above, limited to memories {@code sourceFilter} admits.
   */
  public RecallResult recall(String profileName, String query, int limit, boolean debug, RecallMode requestMode,
                             boolean excludeCodeDerived, String asOf, String knownAsOf, SourceFilter sourceFilter) {
    return retrieve(profileName, query, limit, debug, requestMode, excludeCodeDerived, asOf, knownAsOf,
      sourceFilter, null).result();
  }

  record ScopedResult(RecallResult result, ProfileScope scope) {}

  private static final int CONTEXT_CANDIDATES = 100;

  /** How many memories the reader already has, asked once the profiles and the snapshot to read are known. */
  @FunctionalInterface
  interface AlreadyHeld {
    int count(ProfileScope scope, TemporalSnapshot snapshot);
  }

  /**
   * The evidence a context request chooses from. The caller drops what the reader already has after ranking, so every
   * channel returns that many more: it cannot spend its whole limit on evidence that is then left out.
   */
  ScopedResult contextEvidence(String profileName, String query, String asOf, String knownAsOf, SourceFilter filter,
                               AlreadyHeld held) {
    return retrieve(profileName, query, CONTEXT_CANDIDATES, false, RecallMode.EVIDENCE, false, asOf, knownAsOf, filter, held);
  }

  private ScopedResult retrieve(String profileName, String query, int limit, boolean debug, RecallMode requestMode,
                                boolean excludeCodeDerived, String asOf, String knownAsOf, SourceFilter sourceFilter,
                                AlreadyHeld held) {
    boolean forContext = held != null;
    var snapshot = store.temporalSnapshot(asOf, knownAsOf);
    long totalStart = System.nanoTime();

    var profile = store.findProfile(profileName).orElse(null);
    if (profile == null) {
      // A profile is created lazily on first ingest; recalling one that does not exist yet (e.g. a
      // harness auto-recall before anything has been stored) is not an error — there is simply
      // nothing to recall. Warn and return an empty result rather than throwing.
      LOGGER.warn("recall on unknown profile name={} — no memories to recall, returning empty result", profileName);
      return new ScopedResult(new RecallResult(null, List.of(), List.of(), List.of(), null, snapshot), null);
    }
    LOGGER.debug("recall resolved profile name={} id={}", profileName, profile.id());
    // The profiles below this one are read too. Resolved once, next to the watermark, so every
    // channel of this recall sees the same tree.
    ProfileScope scope = new ProfileScope(profile.id(), store.profileSubtree(profile.id()));

    // Per-profile effective config: global properties overlaid with any pushed overrides. The
    // request's mode wins when set; otherwise the profile's configured default tier applies.
    Retrieval cfg = configResolver.resolve(profile.id()).retrieval();
    RecallMode mode = requestMode != null ? requestMode : cfg.recallMode();
    Pipeline pipeline = buildPipeline(cfg);
    LOGGER.info("recall start profile={} limit={} debug={} mode={} excludeCodeDerived={} queryChars={}",
      profileName, limit, debug, mode, excludeCodeDerived, query == null ? 0 : query.length());

    LOGGER.debug("recall pipeline profile={} wave1Channels={} wave2Channels={} channelLimit={} channelTimeoutMs={}",
      profileName, channelTypes(pipeline.channels()), channelTypes(pipeline.secondWaveChannels()),
      pipeline.channelLimit(), pipeline.channelTimeoutMs());

    // One accumulator for this recall: analyzeQuery, embed, and synthesizeRecall all run on this
    // request thread, so a single main-thread binding captures their real provider token usage.
    InferenceUsageAccumulator inferenceUsage = new InferenceUsageAccumulator();
    InferenceUsageSink.Binding usageBinding = InferenceUsageSink.bind(inferenceUsage);
    try {

      // Tiers below ANALYZED force the deterministic analyzer (no analyzeQuery model call); the HyDE
      // channel then drops out on its own since deterministic analysis produces no hyde statement.
      Timed<QueryAnalysis> analysis = Timed.measure(
        () -> mode.usesModelAnalysis() ? analyze(query) : fallbackAnalyzer.analyze(query));
      LOGGER.debug("recall analysis profile={} topicKeys={} ftsTerms={} entities={} hasHyde={} analysisMs={}",
        profileName, analysis.value().topicKeys().size(), analysis.value().ftsTerms().size(),
        analysis.value().entities().size(), analysis.value().hydeStatement() != null, analysis.millis());

      Timed<Embeddings> embeddings = Timed.measure(() -> embed(query, analysis.value()));
      LOGGER.debug("recall embeddings profile={} queryEmbedding={} hydeEmbedding={} embeddingMs={}",
        profileName, embeddingDimensions(embeddings.value().query()), embeddingDimensions(embeddings.value().hyde()),
        embeddings.millis());

      int channelLimit = pipeline.channelLimit();
      if (forContext) {
        channelLimit = Math.max(channelLimit, Math.min(CONTEXT_CANDIDATES, channelLimit + held.count(scope, snapshot)));
      }
      RetrievalContext context = new RetrievalContext(
        profile.id(), query, analysis.value(),
        embeddings.value().query(), embeddings.value().hyde(), channelLimit)
        .withTemporal(snapshot).withSourceFilter(sourceFilter).withProfileScope(scope);

      List<ChannelDiagnostics> channelDiagnostics = new ArrayList<>();
      List<GraphEvidence> graphEvidence = new ArrayList<>();
      Timed<List<RetrievalCandidate>> hits =
        Timed.measure(() -> runWaves(pipeline, context, channelDiagnostics, graphEvidence));
      // Injection path drops code-indexer-derived memories (one-line symbol summaries the agent can grep
      // for itself) so the limited slots go to the decisions/conventions it can't cheaply re-derive.
      // Filtered before fusion so the limit still yields that many real hits.
      List<RerankDiagnostics> rerankDiagnostics = new ArrayList<>();
      List<SelectionDecision> selectionDiagnostics = debug ? new ArrayList<>() : null;
      Timed<List<RecallCandidate>> fused = Timed.measure(() -> store.atProfileScope(scope, () -> {
        List<RetrievalCandidate> forFusion = excludeCodeDerived
          ? hits.value().stream().filter(h -> !isCodeDerived(h.memory())).toList()
          : hits.value();
        if (forContext) {
          forFusion = forFusion.stream().filter(hit -> !hit.memory().isRawHarvestEvidence()).toList();
        }
        // The stores filter in SQL so limits aren't starved; this covers any channel that doesn't.
        // A derived memory (a cluster synthesis) has no origin of its own: it passes only when every
        // source it was built from would, and an own input keeps it out of an outside-only filter.
        if (!context.sourceFilter().isEmpty()) {
          Map<String, Derivation> derivations = store.derivations(
            forFusion.stream().map(h -> h.memory().id()).collect(Collectors.toSet()));
          forFusion = forFusion.stream()
            .filter(h -> context.sourceFilter().admits(originSourceId(h.memory()), derivations.get(h.memory().id())))
            .toList();
        }
        return labelOwners(scope, fuse(pipeline, forFusion, limit, profile.id(), context, mode, excludeCodeDerived,
          inferenceUsage, rerankDiagnostics, selectionDiagnostics, forContext));
      }));
      if (forContext) {
        // The renderer selects revisions and accounts for delivered text. Unpacked candidates
        // must not inflate ordinary recall's estimated savings.
        return new ScopedResult(new RecallResult(null, fused.value(), List.of(), List.of(), null, snapshot), scope);
      }
      LOGGER.debug("recall fused profile={} rawHits={} evidence={} sources={} fusionMs={}",
        profileName, hits.value().size(), fused.value().size(), sourceCounts(fused.value()), fused.millis());

      // Non-synthesizing tiers skip temporal facts + synthesis entirely: the answer is null and callers
      // (e.g. the injection hooks) consume the raw memories directly.
      Timed<List<TemporalFact>> temporal = Timed.measure(
        () -> {
          List<TemporalFact> facts = new ArrayList<>(mode.synthesizes() ? extractTemporalFacts(query, temporalCandidates(fused.value(), snapshot), snapshot.asOf()) : List.of());
          facts.add(new TemporalFact("Query world time", snapshot.asOf().toString()));
          facts.add(new TemporalFact("Query knowledge cutoff", snapshot.knownAsOf().toString()));
          for (var candidate : fused.value()) for (var validity : store.selectedValidity(candidate.memory().id(), snapshot))
            facts.add(new TemporalFact("Validity of " + candidate.memory().id(), validityFact(candidate.memory(), validity)));
          return facts;
        });
      LOGGER.debug("recall temporal profile={} facts={} temporalMs={}",
        profileName, temporal.value().size(), temporal.millis());

      List<Dispute.Notice> disputes = disputes(fused.value(), snapshot, sourceFilter, excludeCodeDerived);
      List<GraphEvidence> evidence = graphEvidence.stream().distinct().toList();
      Timed<String> answer = Timed.measure(
        () -> mode.synthesizes() ? synthesize(query, temporalCandidates(fused.value(), snapshot), temporal.value(), evidence, disputes) : null);
      LOGGER.debug("recall synthesis profile={} answerChars={} synthesisMs={}",
        profileName, answer.value() == null ? 0 : answer.value().length(), answer.millis());

      store.atProfileScope(scope, () -> {
        recordUsage(profile.id(), fused.value(), answer.value());
        return null;
      });

      RetrievalDiagnostics diagnostics = debug
        ? new RetrievalDiagnostics(analysis.value(), channelDiagnostics, rerankDiagnostics,selectionDiagnostics)
        : null;
      long rerankMs = rerankDiagnostics.stream()
        .mapToLong(RerankDiagnostics::latencyMs).sum();
      RecallTimings timings = new RecallTimings(analysis.millis(), embeddings.millis(), hits.millis(), fused.millis(),
        rerankMs, temporal.millis(), answer.millis(), Timed.elapsedMillis(totalStart));
      LOGGER.info("recall latency profile={} hits={} evidence={} analysisMs={} embeddingMs={} channelsMs={} fusionMs={} rerankMs={} temporalMs={} synthesisMs={} totalMs={}",
        profileName, hits.value().size(), fused.value().size(),
        timings.analysisMs(), timings.embeddingMs(), timings.channelsMs(), timings.fusionMs(), timings.rerankMs(),
        timings.temporalMs(), timings.synthesisMs(), timings.totalMs());
      return new ScopedResult(new RecallResult(answer.value(), temporalCandidates(fused.value(), snapshot), temporal.value(), evidence,
        diagnostics, snapshot, timings, channelDiagnostics,
        answer.value() == null ? null : answeredBy(inferenceUsage), disputes,
        store.atSourceFilter(sourceFilter, () -> store.dependenciesOf(
          fused.value().stream().map(c -> c.memory().id()).filter(Objects::nonNull).toList(), snapshot))), scope);

    } finally {
      usageBinding.close();
      recordInferenceUsage(profile.id(), inferenceUsage);
    }
  }

  /**
   * Accumulate this recall's real provider token usage into the profile's lifetime inference-spend
   * counters, per model tier. Accounting-only and best-effort: a failure here must never break
   * recall, so it is logged and swallowed.
   */
  private void recordInferenceUsage(String profileId, InferenceUsageAccumulator usage) {
    try {
      store.recordInferenceUsage(profileId, usage.lines());
    } catch (RuntimeException e) {
      LOGGER.warn("recording recall inference usage failed ({}); continuing", e.toString());
    }
  }

  /**
   * Accumulate this recall into the profile's lifetime savings counter: the raw source material
   * behind the evidence, minus what the caller actually received in its place. For synthesizing
   * tiers that replacement is the synthesized answer; for the non-synthesizing tiers
   * ({@code EVIDENCE}/{@code ANALYZED}, where {@code answer} is null) the caller is served the raw
   * memory contents, so those tokens are the subtrahend instead of zero. Accounting-only and
   * best-effort: a failure here must never break recall, so it is logged and swallowed.
   */
  private void recordUsage(String profileId, List<RecallCandidate> evidence, String answer) {
    try {
      List<String> ids = evidence.stream()
        .map(c -> c.memory().id())
        .filter(Objects::nonNull)
        .toList();
      long sourceTokens = store.sumActiveSourceTokens(profileId, ids);
      long servedTokens = answer != null
        ? Tokens.estimate(answer)
        : evidence.stream().mapToLong(c -> Tokens.estimate(c.memory().content())).sum();
      store.recordRecallUsage(profileId, sourceTokens, servedTokens);
    } catch (RuntimeException e) {
      LOGGER.warn("recording recall usage failed ({}); continuing", e.toString());
    }
  }

  /**
   * Embed stage: embed the raw query and, when present, the HyDE statement. Best-effort — a null
   * embedding simply disables the corresponding vector channel.
   */
  private Embeddings embed(String query, QueryAnalysis analysis) {
    if (!store.isVectorSearchAvailable()) {
      LOGGER.debug("recall embeddings skipped because vector search is unavailable");
      return new Embeddings(null, null);
    }

    String hyde = analysis.hydeStatement();
    if (hyde == null) {
      LOGGER.debug("recall hyde embedding skipped because analysis did not produce a HyDE statement");
    }

    boolean wantQuery = query != null && !query.isBlank();
    boolean wantHyde = hyde != null && !hyde.isBlank();
    List<String> texts = new ArrayList<>(2);
    if (wantQuery) {
      texts.add(query);
    }
    if (wantHyde) {
      texts.add(hyde);
    }
    if (texts.isEmpty()) {
      return new Embeddings(null, null);
    }

    try {
      List<float[]> vectors = modelGateway.embedAll(texts);
      if (vectors.size() != texts.size()) {
        throw new IllegalStateException("embedAll returned " + vectors.size()
          + " vectors for " + texts.size() + " texts");
      }
      // texts holds the query first and the HyDE statement last, so each flag picks its own end.
      float[] queryEmbedding = wantQuery ? usable(vectors.getFirst()) : null;
      float[] hydeEmbedding = wantHyde ? usable(vectors.getLast()) : null;
      LOGGER.debug("recall embeddings completed texts={} queryDimensions={} hydeDimensions={}",
        texts.size(), embeddingDimensions(queryEmbedding), embeddingDimensions(hydeEmbedding));
      return new Embeddings(queryEmbedding, hydeEmbedding);
    } catch (RuntimeException e) {
      // Fall back rather than null both: an oversized or otherwise unembeddable HyDE statement
      // should not take the query's vector channel down with it.
      LOGGER.warn("recall batch embedding failed ({}); falling back to one call per text", e.toString());
      return new Embeddings(embedQuietly("query", query), embedQuietly("hyde", hyde));
    }
  }

  private static float[] usable(float[] embedding) {
    return (embedding == null || embedding.length == 0) ? null : embedding;
  }

  /**
   * Channel stage: wave 1 runs the primary channels in parallel; wave 2 runs the graph channel
   * seeded from wave-1 hits + query entities. Both waves feed the same weighted RRF downstream.
   */
  private List<RetrievalCandidate> runWaves(Pipeline pipeline, RetrievalContext context,
                                            List<ChannelDiagnostics> diags, List<GraphEvidence> evidenceOut) {
    LOGGER.debug("recall wave=1 start channels={} seedCandidates=0", channelTypes(pipeline.channels()));
    List<RetrievalCandidate> hits =
      new ArrayList<>(runChannels(pipeline, pipeline.channels(), context, diags, evidenceOut));
    LOGGER.debug("recall wave=1 completed hits={}", hits.size());
    if (!pipeline.secondWaveChannels().isEmpty()) {
      int firstWaveHits = hits.size();
      LOGGER.debug("recall wave=2 start channels={} seedCandidates={}",
        channelTypes(pipeline.secondWaveChannels()), firstWaveHits);
      List<RetrievalCandidate> secondWaveHits =
        runChannels(pipeline, pipeline.secondWaveChannels(), context.withSeedCandidates(hits), diags, evidenceOut);
      hits.addAll(secondWaveHits);
      LOGGER.debug("recall wave=2 completed hits={} totalHits={}", secondWaveHits.size(), hits.size());
    }
    return hits;
  }

  /**
   * Fusion stage: weighted RRF, near-duplicate collapse, rerank, then the caller's {@code limit}.
   *
   * <p>The truncation is deliberately last. Applying it before the rerank would make a candidate
   * that RRF ranked below {@code limit} unreachable no matter how relevant it is, which is the
   * promotion the rerank stage exists to perform.
   */
  private List<RecallCandidate> fuse(Pipeline pipeline, List<RetrievalCandidate> hits, int limit,
                                     String profileId, RetrievalContext context, RecallMode mode,
                                     boolean excludeCodeDerived,
                                     InferenceUsageAccumulator usage,
                                     List<RerankDiagnostics> rerankDiagnostics,
                                     List<SelectionDecision> selectionDiagnostics, boolean forContext) {
    List<RecallCandidate> fused = new ArrayList<>(pipeline.fusion().fuse(hits).stream()
      .filter(candidate -> candidate.memory().type()!=MemoryType.CLUSTER ||
        store.eligibleClusterMemory(profileId,candidate.memory().id(),context.temporal(),excludeCodeDerived))
      .toList());
    // Claims can preserve a detail omitted from the short vectorized body.
    // Let these hits pass through the normal reranking and coverage selection.
    Set<String> seen=new java.util.HashSet<>();
    fused.forEach(candidate->seen.add(candidate.memory().id()));
    double claimScore=fused.isEmpty()?0.01:fused.getFirst().score()*.85;
    if(context.sourceFilter().isEmpty()) {
      for(Memory cluster:store.searchClusterClaims(profileId,context.ftsText(),context.queryEmbedding(),context.temporal(),
          excludeCodeDerived,Math.min(30,Math.max(limit*3,10))))
        if(seen.add(cluster.id())) fused.add(new RecallCandidate(cluster,claimScore,"cluster:claim"));
      List<String> seeds=fused.stream().limit(30).map(candidate->candidate.memory().id()).toList();
      for(Memory parent:store.relevantClusterParents(profileId,seeds,context.ftsText(),context.temporal(),
          excludeCodeDerived,30))
        if(seen.add(parent.id())) fused.add(new RecallCandidate(parent,claimScore*.9,"cluster:parent"));
    }

    // One store read serves both consumers: the collapse pass's semantic half and the rerank
    // stage's cosine term score the same candidates against the same map — but collapse then
    // deliberately ignores the code-derived entries in it (its own exemption, applied where the
    // vectors are actually consumed), while the rerank stage's cosine term does not exempt anyone.
    boolean wantVectors = pipeline.semanticDuplicateThreshold() > 0.0
      || (pipeline.rerank().enabled() && pipeline.rerank().semanticWeight() > 0.0
      && context.queryEmbedding() != null);
    Map<String, float[]> vectors = wantVectors ? embeddingsForCandidates(profileId, fused) : Map.of();

    // Context deduplicates complete labelled units after resolving provenance and validity.
    List<RecallCandidate> distinct = forContext ? fused : collapseNearDuplicates(fused, pipeline.nearDuplicateThreshold(),
      pipeline.semanticDuplicateThreshold(), vectors);

    List<RecallCandidate> reranked = rerank(pipeline, distinct, vectors, context, mode, usage,
      rerankDiagnostics);

    List<RecallCandidate> selected=selectComplementary(profileId,context.query(),context.temporal(),
      reranked,selectionDiagnostics);
    return selected.size() > limit ? List.copyOf(selected.subList(0, limit)) : selected;
  }

  private List<RecallCandidate> selectComplementary(String profileId,String query,
      TemporalSnapshot snapshot,List<RecallCandidate> ranked,List<SelectionDecision> decisions) {
    List<RecallCandidate> selected=new ArrayList<>();
    List<RecallCandidate> uncoveredClusters=new ArrayList<>();
    Set<String> represented=new java.util.HashSet<>();
    for(RecallCandidate candidate:ranked) {
      if(candidate.memory().type()==MemoryType.CLUSTER) {
        Set<String> covered=store.clusterCoveredOriginals(profileId,candidate.memory().id(),query,snapshot);
        if(covered.isEmpty()) {
          uncoveredClusters.add(candidate);
          decide(decisions,candidate,"deferred","no matching verified coverage",covered);
          continue;
        }
        if(represented.containsAll(covered)) {
          decide(decisions,candidate,"suppressed","matching evidence already represented",covered);
          continue;
        }
        selected.add(candidate);
        represented.addAll(covered);
        decide(decisions,candidate,"selected",candidate.source().contains("cluster:parent")
          ?"parent promoted for relevant claims or branches":"matching cluster claims cover new evidence",covered);
      } else if(represented.add(candidate.memory().id())) {
        selected.add(candidate);
        decide(decisions,candidate,"selected","matching detail remains available as an original",
          Set.of(candidate.memory().id()));
      } else {
        decide(decisions,candidate,"suppressed","original already represented",
          Set.of(candidate.memory().id()));
      }
    }
    selected.addAll(uncoveredClusters);
    for(RecallCandidate candidate:uncoveredClusters)
      decide(decisions,candidate,"fallback","summary has no verified matching coverage",Set.of());
    return selected;
  }

  private static void decide(List<SelectionDecision> decisions,RecallCandidate candidate,
                             String action,String reason,Set<String> evidence) {
    if(decisions!=null) decisions.add(new SelectionDecision(candidate.memory().id(),action,reason,
      evidence.stream().sorted().toList()));
  }

  /**
   * Rerank stage: the deterministic re-scorer in every tier, the model reranker only where the tier
   * already pays for model analysis. Bounded, best-effort, and incapable of failing the recall —
   * every path out of here either improves the order or returns it untouched.
   */
  private List<RecallCandidate> rerank(Pipeline pipeline, List<RecallCandidate> candidates,
                                       Map<String, float[]> vectors, RetrievalContext context,
                                       RecallMode mode, InferenceUsageAccumulator usage,
                                       List<RerankDiagnostics> diagnosticsOut) {
    RerankSettings settings = pipeline.rerank();
    if (!settings.enabled() || candidates.size() < 2) {
      return candidates;
    }

    int windowSize = Math.min(settings.window(), candidates.size());
    List<RecallCandidate> window = List.copyOf(candidates.subList(0, windowSize));
    List<RecallCandidate> tail = List.copyOf(candidates.subList(windowSize, candidates.size()));

    RerankInput input = new RerankInput(context.query(), context.queryEmbedding(), window,
      vectors, settings);

    RerankOutcome rescored = semanticRescorer.rerank(input);
    diagnosticsOut.add(rescored.diagnostics());

    List<RecallCandidate> ordered = rescored.candidates();
    if (settings.modelEnabled() && mode.usesModelAnalysis()) {
      RerankOutcome modelOutcome = runModelRerank(
        new RerankInput(context.query(), context.queryEmbedding(), ordered, vectors, settings),
        settings, usage);
      diagnosticsOut.add(modelOutcome.diagnostics());
      ordered = modelOutcome.candidates();
    }

    if (tail.isEmpty()) {
      return ordered;
    }
    List<RecallCandidate> combined = new ArrayList<>(ordered.size() + tail.size());
    combined.addAll(ordered);
    combined.addAll(tail);
    return List.copyOf(combined);
  }

  /**
   * Run the model reranker on a virtual thread, bounded by the configured timeout — the same
   * best-effort posture {@link #runChannels} gives a non-critical channel.
   *
   * <p>The usage accumulator is re-bound <em>inside</em> the worker because
   * {@link InferenceUsageSink} is thread-bound and virtual threads do not inherit thread-locals.
   * On a timeout this method returns a pass-through immediately, but the submitted task keeps
   * running: {@code exec}'s try-with-resources {@code close()} blocks until it terminates, so a
   * timed-out rerank's tokens always land on the (LongAdder-striped) accumulator <em>before</em>
   * {@code recordInferenceUsage} reads it, never after — nothing here goes unbilled.
   *
   * <p>What that blocking teardown actually costs: a wedged provider call can hold this recall's
   * thread well past {@code rerankTimeoutMs}, because the HTTP call is only as interruptible as
   * the request factory makes it and none of the chat clients configure a read timeout.
   * {@code timeoutMs} bounds how long the recall <em>waits</em> for the result, not how long the
   * underlying call keeps running — the bound on total recall latency is soft, not hard.
   */
  private RerankOutcome runModelRerank(RerankInput input, RerankSettings settings,
                                       InferenceUsageAccumulator usage) {
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<RerankOutcome> future = exec.submit(() -> {
        try (InferenceUsageSink.Binding binding = InferenceUsageSink.bind(usage)) {
          return modelReranker.rerank(input);
        }
      });
      try {
        return future.get(settings.timeoutMs(), TimeUnit.MILLISECONDS);
      } catch (TimeoutException | ExecutionException | InterruptedException e) {
        if (e instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        future.cancel(true);
        LOGGER.warn("rerank stage failed/timed out ({}); keeping fused order", e.toString());
        return RerankOutcome.passThrough(input.candidates(), ModelReranker.STAGE, settings.timeoutMs());
      }
    }
  }

  /**
   * Drop results that restate one already kept, preserving fused rank order.
   *
   * <p>Fusion groups by memory id, which is exactly what it should do — but the same statement
   * stored several times under drifted topic keys is several ids, so a single fact could fill the
   * whole result list. Collapsing here, <em>before</em> the limit is applied, means the freed slots
   * go to distinct memories rather than being lost.
   *
   * <p>Each candidate is compared only against the representatives already kept, so a chain of
   * pairwise-similar-but-collectively-different memories cannot collapse transitively: dropping a
   * candidate requires it to be similar to something that survived, not merely to something that
   * did not.
   *
   * <p>Two measures run in the same pass and either one firing is enough. Shingle-Jaccard catches a
   * <em>restatement</em> — the same sentence rewritten — but its trigrams encode word order, so it is
   * structurally blind to a <em>paraphrase</em>: one fact carried by different words. Measured on
   * this repository, three memories restating the module layout score 0.03-0.08 on trigrams and
   * 0.76-0.83 on embedding cosine. The semantic half is what sees those, and it costs one store read
   * — the vectors are already persisted, so no model call is involved.
   *
   * <p>Code-indexer memories are exempt from both: their summaries are templated, so two of them
   * describing different source files score as near-identical — 0.85-0.90 by cosine, higher than any
   * genuine duplicate — and collapsing them would hide a real result.
   */
  private List<RecallCandidate> collapseNearDuplicates(
    List<RecallCandidate> ranked, double threshold, double semanticThreshold,
    Map<String, float[]> embeddings) {
    if ((threshold <= 0.0 && semanticThreshold <= 0.0) || ranked.size() < 2) {
      return ranked;
    }
    Map<String, float[]> vectors = semanticThreshold <= 0.0 ? Map.of() : embeddings;

    List<RecallCandidate> kept = new ArrayList<>(ranked.size());
    List<Set<String>> keptShingles = new ArrayList<>(ranked.size());
    List<float[]> keptVectors = new ArrayList<>(ranked.size());
    for (RecallCandidate candidate : ranked) {
      boolean exempt = isCodeDerived(candidate.memory()) || candidate.memory().type()==MemoryType.CLUSTER;
      // An empty shingle set and a null vector never match, which is how the exemption is expressed.
      Set<String> shingles = exempt ? Set.of() : TextSimilarity.shingles(candidate.memory().content());
      float[] vector = exempt ? null : vectors.get(candidate.memory().id());

      boolean duplicate = false;
      for (int i = 0; i < kept.size() && !duplicate; i++) {
        duplicate = (threshold > 0.0 && TextSimilarity.jaccard(shingles, keptShingles.get(i)) >= threshold)
          || (semanticThreshold > 0.0 && vector != null && keptVectors.get(i) != null
          && Vectors.cosine(vector, keptVectors.get(i)) >= semanticThreshold);
      }
      if (!duplicate) {
        kept.add(candidate);
        keptShingles.add(shingles);
        keptVectors.add(vector);
      }
    }
    if (kept.size() < ranked.size()) {
      LOGGER.debug("recall collapsed {} near-duplicate result(s) of {}",
        ranked.size() - kept.size(), ranked.size());
    }
    return kept;
  }

  /**
   * Embeddings for every fused candidate, in one store read shared by the collapse pass and the
   * rerank stage. Deliberately unfiltered: collapse applies its own code-derived exemption where
   * the vectors are actually consumed ({@link #collapseNearDuplicates}), and the rerank stage's
   * {@code SemanticRescorer} applies no exemption at all, so pre-filtering here would silently
   * starve it of vectors for every code-derived candidate. A backend that does not implement the
   * lookup returns an empty map, which degrades to the lexical check (for collapse) or an
   * unblended score (for rerank) rather than failing the recall.
   */
  private Map<String, float[]> embeddingsForCandidates(String profileId, List<RecallCandidate> ranked) {
    List<String> ids = ranked.stream()
      .map(candidate -> candidate.memory().id())
      .toList();
    if (ids.isEmpty()) {
      return Map.of();
    }
    try {
      return store.embeddingsFor(profileId, ids);
    } catch (RuntimeException e) {
      LOGGER.debug("recall semantic collapse unavailable, falling back to lexical: {}", e.getMessage());
      return Map.of();
    }
  }

  /**
   * Temporal stage: deterministic temporal facts over the fused evidence (date math in Java).
   */
  private List<TemporalFact> extractTemporalFacts(String query, List<RecallCandidate> fused, Instant asOf) {
    List<Memory> evidence = fused.stream().map(RecallCandidate::memory).toList();
    return temporalExtractor.extract(query, asOf, evidence);
  }

  /**
   * Synthesis stage: the large model composes the answer from the fused evidence and temporal facts.
   * A failure here is genuine (mapped to 503), not soft.
   */
  private List<RecallCandidate> temporalCandidates(List<RecallCandidate> candidates,
      TemporalSnapshot snapshot) {
    return candidates.stream().map(candidate -> {
      if (candidate.memory().isRawHarvestEvidence()) return candidate;
      var selected = store.selectedValidity(candidate.memory().id(), snapshot);
      if (selected.isEmpty()) return store.supportsTemporalHistory() ? null : candidate;
      Memory m = candidate.memory();
      Memory projected = new Memory(m.id(), m.sessionId(), m.type(), m.content(), m.topicKey(), null, false,
        m.type()==MemoryType.CLUSTER?m.payload():selected.getFirst().sourcePayload(), m.embedText(), m.createdAt());
      return new RecallCandidate(projected, candidate.score(), candidate.source(), candidate.ownerProfile());
    }).filter(Objects::nonNull).toList();
  }

  /**
   * Names each memory's profile when the recall read a subtree. A single-profile recall is returned
   * as is, so neither its result nor its synthesis prompt changes.
   */
  private List<RecallCandidate> labelOwners(ProfileScope scope, List<RecallCandidate> fused) {
    if (scope.isSingle() || fused.isEmpty()) {
      return fused;
    }
    Map<String, String> owners = store.memoryOwnerNames(fused.stream().map(c -> c.memory().id()).toList());
    return fused.stream()
      .map(c -> owners.containsKey(c.memory().id()) ? c.ownedBy(owners.get(c.memory().id())) : c)
      .toList();
  }

  /**
   * The member of the big slot that answered this recall. Synthesis is the only big-slot call of a
   * recall, so the accumulator bound to it holds exactly the member that wrote the answer, or the
   * last one when it moved to the fallback in between.
   */
  private static ServedBy answeredBy(InferenceUsageAccumulator usage) {
    return usage.servedBy(Slot.BIG).stream().reduce((_, last) -> last).orElse(null);
  }

  private String synthesize(String query, List<RecallCandidate> fused, List<TemporalFact> temporalFacts,
                            List<GraphEvidence> graphEvidence, List<Dispute.Notice> disputes) {
    return modelGateway.synthesizeRecall(query, fused, temporalFacts, graphEvidence,
      disputes.stream().map(Dispute.Notice::dispute).toList());
  }

  /**
   * The open disputes this recall must warn about. Both sides pass the recall's own source filter, and a recall that
   * leaves out code-derived memories does not quote one as a counterpart either.
   */
  private List<Dispute.Notice> disputes(List<RecallCandidate> recalled, TemporalSnapshot snapshot, SourceFilter filter,
                                        boolean excludeCodeDerived) {
    List<String> ids = recalled.stream().map(c -> c.memory().id()).filter(Objects::nonNull).toList();
    List<Dispute.Notice> found = store.atSourceFilter(filter, () -> store.openDisputes(ids, snapshot));
    return excludeCodeDerived
      ? found.stream().filter(n -> n.dispute().sides().stream()
          .noneMatch(side -> CodeIndexingService.CODE_SESSION.equals(side.sessionId()))).toList()
      : found;
  }

  /**
   * Analysis stage: model-driven analysis, falling back to the deterministic analyzer when the
   * model is down.
   */
  private QueryAnalysis analyze(String query) {
    try {
      return modelGateway.analyzeQuery(query);
    } catch (RuntimeException e) {
      LOGGER.warn("query analysis via model failed ({}); using deterministic fallback", e.toString());
      return fallbackAnalyzer.analyze(query);
    }
  }

  /**
   * Embed best-effort: skip entirely when vector search is off; never fail recall on embed error.
   */
  private float[] embedQuietly(String label, String text) {
    if (text == null || text.isBlank()) {
      LOGGER.debug("recall {} embedding skipped because text is blank", label);
      return null;
    }

    try {
      float[] embedding = modelGateway.embed(text);
      LOGGER.debug("recall {} embedding completed dimensions={} textChars={}",
        label, embeddingDimensions(embedding), text.length());
      return (embedding == null || embedding.length == 0) ? null : embedding;
    } catch (RuntimeException e) {
      LOGGER.warn("recall {} embedding failed ({}); corresponding vector channel will be skipped",
        label, e.toString());
      return null;
    }
  }

  /**
   * Fan the channels out on virtual threads, bound each by {@code channelTimeoutMs}. Critical
   * (local-storage) channel failures abort the recall; best-effort vector channels that fail or
   * time out are logged and contribute nothing.
   */
  private List<RetrievalCandidate> runChannels(Pipeline pipeline,
                                               List<RetrievalChannel> channelsToRun,
                                               RetrievalContext ctx,
                                               List<ChannelDiagnostics> diags,
                                               List<GraphEvidence> evidenceOut) {

    List<RetrievalCandidate> all = new ArrayList<>();

    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Map<RetrievalChannel, Future<Timed<RetrievalChannel.ChannelResult>>> futures = new LinkedHashMap<>();
      for (RetrievalChannel channel : channelsToRun) {
        if (ctx.temporal() != null && ctx.temporal().explicit()
            && (channel.type() == RetrievalChannelType.SYMBOL_FTS || channel.type() == RetrievalChannelType.CODE_GRAPH)) continue;
        LOGGER.debug("retrieval channel {} scheduled critical={} limit={} seedCandidates={}",
          channel.type(), channel.critical(), ctx.limit(), ctx.seedCandidates().size());
        futures.put(channel, exec.submit(() -> {
          LOGGER.debug("retrieval channel {} started", channel.type());
          return Timed.measure(() -> store.atProfileScope(ctx.profileScope(), () -> store.atSourceFilter(ctx.sourceFilter(),
            () -> store.atSnapshot(ctx.temporal(), () -> channel.retrieveWithEvidence(ctx)))));
        }));
      }

      futures.forEach((channel, value) -> {
        try {
          Timed<RetrievalChannel.ChannelResult> result = value.get(pipeline.channelTimeoutMs(), TimeUnit.MILLISECONDS);
          all.addAll(result.value().candidates());
          evidenceOut.addAll(result.value().evidence());
          LOGGER.debug("retrieval channel {} completed hits={} evidence={} ms={}",
            channel.type(), result.value().candidates().size(), result.value().evidence().size(), result.millis());
          diags.add(new ChannelDiagnostics(channel.type(), result.millis(), result.value().candidates().size(), false));
        } catch (TimeoutException | ExecutionException | InterruptedException e) {
          if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
          }

          handleChannelFailure(channel, e, diags, pipeline.channelTimeoutMs());
        }
      });
    }

    return all;
  }

  private void handleChannelFailure(RetrievalChannel channel, Exception e, List<ChannelDiagnostics> diags,
                                    long channelTimeoutMs) {
    Throwable cause = (e instanceof ExecutionException && e.getCause() != null) ? e.getCause() : e;

    if (channel.critical()) {
      LOGGER.error("critical retrieval channel {} failed", channel.type(), cause);
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new IllegalStateException("retrieval channel " + channel.type() + " failed", cause);
    }

    LOGGER.warn("retrieval channel {} failed/timed out ({}); skipping", channel.type(), cause.toString());
    diags.add(new ChannelDiagnostics(channel.type(), channelTimeoutMs, 0, true));
  }

  /**
   * The retrieval machinery for one recall, built from the profile's effective config. Channels
   * are cheap stateless wrappers over the stores, so per-recall construction lets each profile
   * tune weights, waves, and limits independently.
   */
  private record Pipeline(ReciprocalRankFusion fusion,
                          List<RetrievalChannel> channels,
                          List<RetrievalChannel> secondWaveChannels,
                          int channelLimit,
                          long channelTimeoutMs,
                          double nearDuplicateThreshold,
                          double semanticDuplicateThreshold,
                          RerankSettings rerank) {
  }

  /**
   * Embeddings for the vector channels: the raw query and the HyDE statement (either may be null).
   */
  private record Embeddings(float[] query, float[] hyde) {
  }
}
