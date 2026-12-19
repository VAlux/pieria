package dev.alvo.pieria.model;

import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.importance.AssessmentItem;
import dev.alvo.pieria.importance.ModelJudgement;
import dev.alvo.pieria.ingestion.model.Chunk;
import dev.alvo.pieria.ingestion.model.Classification;
import dev.alvo.pieria.domain.graph.Entity;
import dev.alvo.pieria.ingestion.model.UnifiedCandidate;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.retrieval.model.QueryAnalysis;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.RerankLabel;
import dev.alvo.pieria.ingestion.model.VerificationResult;
import dev.alvo.pieria.ingestion.model.VerificationVerdict;
import dev.alvo.pieria.retrieval.model.TemporalFact;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Deterministic, network-free {@link ModelGateway} test double, shared across module test suites
 * (model + api). All methods produce predictable output derived from their inputs so tests can
 * assert exact values. Set {@link #setUnavailable(boolean)} to make every call raise
 * {@link ModelUnavailableException} (for verifying 503 mapping).
 *
 * <h2>Content sentinels (case-insensitive substrings) that drive deterministic behavior</h2>
 * Integration / service tests can embed these substrings in candidate content to force a path:
 * <ul>
 *   <li>{@code UNSUPPORTED} — {@link #verify} returns {@link VerificationVerdict#DROP}.</li>
 *   <li>{@code TYPO} — {@link #verify} returns {@link VerificationVerdict#CORRECT} with content
 *       {@code "corrected: " + originalContent}; otherwise verify returns
 *       {@link VerificationVerdict#PASS} echoing the original content.</li>
 *   <li>{@code EVENT} — {@link #classify} assigns {@link MemoryType#EVENT} (topicKey {@code null}).</li>
 *   <li>{@code INSTRUCTION} — {@link #classify} assigns {@link MemoryType#INSTRUCTION}.</li>
 *   <li>{@code TASK} — {@link #classify} assigns {@link MemoryType#TASK} (topicKey {@code null}).</li>
 *   <li>otherwise {@link #classify} assigns {@link MemoryType#FACT}.</li>
 * </ul>
 * For keyed types (FACT, INSTRUCTION) the topicKey is {@code "topic." + firstWordLowercased}.
 * {@link #extractUnified} yields one candidate per chunk (content
 * {@code "chunk:<index>:" + transcript}) classified via {@link #classify}.
 * {@link #classify} always returns 3 interrogative queries.
 * {@link #analyzeQuery} lowercases + splits the query on non-alphanumerics into terms; it returns
 * those terms as {@code ftsTerms}, a single topicKey {@code "topic." + firstTerm} (empty list if no
 * terms), and a {@code hydeStatement} of {@code "answer: " + query.strip()} (or {@code null} for a
 * blank/null query). Honors {@link #setUnavailable(boolean)}.
 */
public class FakeModelGateway implements ModelGateway {

  /**
   * Fixed embedding width returned by {@link #embed(String)}.
   */
  public static final int EMBEDDING_DIMENSION = 1024;

  private boolean unavailable;
  private boolean extractionModelMissing;
  private boolean failSummaries;
  private dev.alvo.pieria.model.slots.SlotRole servingRole;
  private dev.alvo.pieria.model.slots.SlotRole failingRole;

  /**
   * Every {@link #summarizeCode} input, in call order — lets tests count model calls (skip
   * behavior) and inspect the evidence each summary prompt was given.
   */
  public final List<CodeSummaryInput> summarizeCalls = new java.util.ArrayList<>();

  /**
   * Every {@link #rerankCandidates} content list, in call order — lets tests count model calls
   * (proving EVIDENCE recalls make none) and inspect exactly what the prompt would have been given.
   */
  public final List<List<String>> rerankedContents = new java.util.ArrayList<>();

  /** The reply {@link #writeWikiOutline} returns; {@code null} makes it throw {@link ModelUnavailableException}. */
  public String outlineReply;

  /**
   * The reply {@link #writeWikiCuration} returns; {@code null} (the default) decides every candidate in the
   * prompt a {@code topic}, and a reply of {@code "unavailable"} is not special, so set a {@link #curationFailure}
   * to make it throw.
   */
  public String curationReply;

  /** When true, {@link #writeWikiCuration} throws {@link ModelUnavailableException}. */
  public boolean curationFailure;

  /** Replies {@link #writeWikiArticle} returns first, in order. */
  public final java.util.Deque<String> articleReplies = new java.util.concurrent.ConcurrentLinkedDeque<>();

  /** The reply {@link #writeWikiArticle} returns once {@link #articleReplies} is empty; {@code null} throws. */
  public String articleReply;

  /** Every wiki prompt received, outline and article, in call order. */
  public final List<String> prompts = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** The highest number of {@link #writeWikiArticle} calls that were in flight at once. */
  public volatile int maxConcurrentArticleCalls;

  private final java.util.concurrent.atomic.AtomicInteger articleCallsInFlight =
    new java.util.concurrent.atomic.AtomicInteger();

  /** How many times {@link #rerankCandidates} was called. */
  public int rerankCalls;

  private List<RerankLabel> rerankLabels = List.of();

  /**
   * Labels the next {@link #rerankCandidates} call returns. Left unset, the fake reports "no
   * signal" (an empty list), which is the pass-through case.
   */
  public void setRerankLabels(List<RerankLabel> labels) {
    this.rerankLabels = labels == null ? List.of() : List.copyOf(labels);
  }

  private final List<Integer> assessBatchSizes = new ArrayList<>();
  private Function<AssessmentItem, ModelJudgement> importanceJudge =
    item -> new ModelJudgement(Importance.NORMAL, AnchorKind.NONE, "", "fake");
  private List<ModelJudgement> importanceReply;

  /**
   * How {@link #assessImportance} judges each item when no batch reply is scripted. Default:
   * {@code NORMAL}, no anchor, reason {@code "fake"}. The judge may return {@code null} for an item
   * to model an unusable answer.
   */
  public void setImportanceJudge(Function<AssessmentItem, ModelJudgement> judge) {
    this.importanceJudge = judge;
  }

  /**
   * One scripted batch reply: the next {@link #assessImportance} call returns it as given (it may
   * contain nulls, or be empty for "no answer"), then the judge takes over again.
   */
  public void setImportanceReply(List<ModelJudgement> reply) {
    this.importanceReply = reply == null ? null : Collections.unmodifiableList(new ArrayList<>(reply));
  }

  /** The size of each {@link #assessImportance} batch, in call order. */
  public List<Integer> assessBatchSizes() {
    return List.copyOf(assessBatchSizes);
  }

  /**
   * When {@code true}, every method throws {@link ModelUnavailableException}.
   */
  public void setUnavailable(boolean unavailable) {
    this.unavailable = unavailable;
  }

  /**
   * When {@code true}, the provider answers but does not serve the extraction model (not pulled, or
   * the key is rejected): {@link #isModelProviderReachable()} still holds, {@link #isExtractionModelUsable()}
   * does not, and graph extraction degrades to empty fragments as a production gateway's does.
   */
  public void setExtractionModelMissing(boolean extractionModelMissing) {
    this.extractionModelMissing = extractionModelMissing;
  }

  /**
   * When {@code true}, only {@link #summarizeCode} throws {@link ModelUnavailableException} —
   * for asserting the summarizer's per-target failure isolation.
   */
  public void setFailSummaries(boolean failSummaries) {
    this.failSummaries = failSummaries;
  }

  private void failIfUnavailable() {
    if (unavailable) {
      throw new ModelUnavailableException("fake model is unavailable");
    }
  }

  /** Reflects {@link #setUnavailable(boolean)} so a test can simulate a down provider for pre-flight
   *  reachability checks (e.g. {@code GraphAdoptionService}). */
  @Override
  public boolean isModelProviderReachable() {
    return !unavailable;
  }

  /** How many times {@link #isExtractionModelUsable()} was asked, for asserting when callers probe. */
  public final java.util.concurrent.atomic.AtomicInteger extractionModelChecks = new java.util.concurrent.atomic.AtomicInteger();

  /** Reachability, minus {@link #setExtractionModelMissing(boolean)}. */
  @Override
  public boolean isExtractionModelUsable() {
    extractionModelChecks.incrementAndGet();
    return isModelProviderReachable() && !extractionModelMissing;
  }

  /** The fake's configured extraction model, so error messages that name it can be asserted. */
  @Override
  public String extractionModelName() {
    return "fake-small";
  }

  /**
   * Report every call as served by a fake member in {@code role}, the way the real gateway records
   * the serving member into the bound usage accumulator. A role forced by
   * {@link dev.alvo.pieria.model.slots.ModelRoleOverride} wins. {@code null} (the default) records
   * nothing.
   */
  public void setServingRole(dev.alvo.pieria.model.slots.SlotRole role) {
    this.servingRole = role;
  }

  /** Make an importance assessment forced to {@code role} report no answer, as a failing member would. */
  public void setFailingRole(dev.alvo.pieria.model.slots.SlotRole role) {
    this.failingRole = role;
  }

  private void recordServed(dev.alvo.pieria.model.slots.Slot slot) {
    if (servingRole == null) {
      return;
    }
    dev.alvo.pieria.model.slots.SlotRole forced = dev.alvo.pieria.model.slots.ModelRoleOverride.current();
    dev.alvo.pieria.model.slots.SlotRole role = forced != null ? forced : servingRole;
    dev.alvo.pieria.model.usage.InferenceUsageSink.current().recordServed(
      new dev.alvo.pieria.model.slots.ServedBy(slot, role, "fake-" + role.wire(), "fake-" + slot.wire()));
  }

  @Override
  public List<UnifiedCandidate> extractUnified(Chunk chunk) {
    failIfUnavailable();
    recordServed(dev.alvo.pieria.model.slots.Slot.SMALL);
    if (chunk == null || chunk.transcript() == null || chunk.transcript().isBlank()) {
      return List.of();
    }
    String content = "chunk:" + chunk.index() + ":" + chunk.transcript();
    return List.of(new UnifiedCandidate(content, classify(content), chunk.index(), "extract"));
  }

  @Override
  public VerificationResult verify(String content, String transcript) {
    failIfUnavailable();
    if (content == null || content.isBlank()) {
      return new VerificationResult(VerificationVerdict.DROP, "", "empty candidate");
    }
    String upper = content.toUpperCase(Locale.ROOT);
    if (upper.contains("UNSUPPORTED")) {
      return new VerificationResult(VerificationVerdict.DROP, "", "unsupported by transcript");
    }
    if (upper.contains("TYPO")) {
      return new VerificationResult(VerificationVerdict.CORRECT, "corrected: " + content, "fixed typo");
    }
    return new VerificationResult(VerificationVerdict.PASS, content, "supported");
  }

  @Override
  public Classification classify(String content) {
    failIfUnavailable();
    if (content == null || content.isBlank()) {
      throw new IllegalArgumentException("content must not be blank");
    }
    String upper = content.toUpperCase(Locale.ROOT);
    MemoryType type;
    if (upper.contains("EVENT")) {
      type = MemoryType.EVENT;
    } else if (upper.contains("INSTRUCTION")) {
      type = MemoryType.INSTRUCTION;
    } else if (upper.contains("TASK")) {
      type = MemoryType.TASK;
    } else {
      type = MemoryType.FACT;
    }
    String firstWord = content.strip().split("\\s+", 2)[0].toLowerCase(Locale.ROOT)
      .replaceAll("[^a-z0-9]", "");
    String topicKey = (type == MemoryType.FACT || type == MemoryType.INSTRUCTION)
      ? "topic." + firstWord
      : null;
    List<String> queries = List.of(
      "what is " + firstWord + "?",
      "tell me about " + firstWord,
      "details on " + firstWord);
    return new Classification(type, topicKey, queries, "{}");
  }

  /**
   * Deterministic graph extraction for ingestion tests. Sentinels (case-insensitive):
   * {@code FAILGRAPH} throws (to verify degradability), {@code NOGRAPH} yields an empty fragment.
   * Otherwise the first two whitespace tokens become two {@code concept} entities joined by a
   * {@code "relates to"} edge, so callers can assert exact graph rows.
   */
  @Override
  public GraphFragment extractGraph(String content) {
    failIfUnavailable();
    if (extractionModelMissing || content == null || content.isBlank()) {
      return GraphFragment.empty();
    }
    String upper = content.toUpperCase(Locale.ROOT);
    if (upper.contains("FAILGRAPH")) {
      throw new ModelUnavailableException("fake graph extraction failure");
    }
    if (upper.contains("NOGRAPH")) {
      return GraphFragment.empty();
    }
    String[] words = content.strip().split("\\s+");
    String a = words.length > 0 ? words[0].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "") : "";
    String b = words.length > 1 ? words[1].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "") : "";
    if (a.isEmpty() || b.isEmpty()) {
      return GraphFragment.empty();
    }
    List<Entity> entities = List.of(Entity.of("concept", a, "{}"), Entity.of("concept", b, "{}"));
    List<GraphFragment.EdgeTriple> triples =
      List.of(new GraphFragment.EdgeTriple(a, "concept", "relates to", b, "concept"));
    return new GraphFragment(entities, triples);
  }

  @Override
  public QueryAnalysis analyzeQuery(String query) {
    failIfUnavailable();
    if (query == null || query.isBlank()) {
      return new QueryAnalysis(List.of(), List.of(), List.of(), null);
    }
    List<String> terms = new java.util.ArrayList<>();
    for (String token : query.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
      if (!token.isBlank() && !terms.contains(token)) {
        terms.add(token);
      }
    }
    List<String> topicKeys = terms.isEmpty() ? List.of() : List.of("topic." + terms.get(0));
    return new QueryAnalysis(topicKeys, terms, terms, "answer: " + query.strip());
  }

  @Override
  public List<RerankLabel> rerankCandidates(String query, List<String> contents) {
    rerankCalls++;
    rerankedContents.add(contents == null ? List.of() : List.copyOf(contents));
    failIfUnavailable();
    return rerankLabels;
  }

  @Override
  public List<ModelJudgement> assessImportance(List<String> priorities, List<AssessmentItem> items) {
    assessBatchSizes.add(items == null ? 0 : items.size());
    failIfUnavailable();
    if (failingRole != null && failingRole == dev.alvo.pieria.model.slots.ModelRoleOverride.current()) {
      // The real gateway reports a failed assessment call as no answer.
      return List.of();
    }
    recordServed(dev.alvo.pieria.model.slots.Slot.SMALL);
    if (importanceReply != null) {
      List<ModelJudgement> reply = importanceReply;
      importanceReply = null;
      return reply;
    }
    List<ModelJudgement> out = new ArrayList<>();
    for (AssessmentItem item : items) {
      out.add(importanceJudge.apply(item));
    }
    return Collections.unmodifiableList(out);
  }

  @Override
  public String synthesizeRecall(String query, List<RecallCandidate> candidates) {
    failIfUnavailable();
    recordServed(dev.alvo.pieria.model.slots.Slot.BIG);
    int count = candidates == null ? 0 : candidates.size();
    return "Answer to '" + query + "' from " + count + " candidate(s).";
  }

  /**
   * Surfaces the temporal-fact count so retrieval-pipeline tests can assert that deterministic
   * temporal facts reached synthesis. The candidate contents are echoed so callers can also assert
   * which fused memories were passed in.
   */
  @Override
  public String synthesizeRecall(String query, List<RecallCandidate> candidates,
                                 List<TemporalFact> temporalFacts) {
    failIfUnavailable();
    int count = candidates == null ? 0 : candidates.size();
    int temporal = temporalFacts == null ? 0 : temporalFacts.size();
    String contents = candidates == null ? "" : candidates.stream()
      .map(c -> c.memory().content())
      .collect(java.util.stream.Collectors.joining("; "));
    return "Answer to '" + query + "' from " + count + " candidate(s), "
      + temporal + " temporal fact(s): " + contents;
  }

  /**
   * Surfaces the code-graph evidence count and rendered lines so retrieval-pipeline tests can
   * assert that the ephemeral edge evidence reached synthesis.
   */
  @Override
  public String synthesizeRecall(String query, List<RecallCandidate> candidates,
                                 List<TemporalFact> temporalFacts,
                                 List<dev.alvo.pieria.retrieval.model.GraphEvidence> graphEvidence) {
    String base = synthesizeRecall(query, candidates, temporalFacts);
    if (graphEvidence == null || graphEvidence.isEmpty()) {
      return base;
    }
    String lines = graphEvidence.stream()
      .map(dev.alvo.pieria.retrieval.model.GraphEvidence::render)
      .collect(java.util.stream.Collectors.joining("; "));
    return base + " | " + graphEvidence.size() + " code edge(s): " + lines;
  }

  /**
   * Deterministic prose embedding the input's level, subject, and evidence counts so tests can
   * assert exact stored content and which evidence reached the prompt.
   */
  @Override
  public String summarizeCode(CodeSummaryInput input) {
    failIfUnavailable();
    if (failSummaries) {
      throw new ModelUnavailableException("fake summaries are unavailable");
    }
    summarizeCalls.add(input);
    recordServed(dev.alvo.pieria.model.slots.Slot.BIG);
    dev.alvo.pieria.model.slots.SlotRole forced = dev.alvo.pieria.model.slots.ModelRoleOverride.current();
    return "summary[" + input.level().name().toLowerCase(Locale.ROOT) + ":" + input.subjectPath()
      + "] outlines=" + input.outlines().size() + " children=" + input.childSummaries().size()
      + (forced == null ? "" : " via " + forced.wire());
  }

  @Override
  public float[] embed(String text) {
    failIfUnavailable();
    float[] vector = new float[EMBEDDING_DIMENSION];
    int hash = text == null ? 0 : text.hashCode();
    for (int i = 0; i < vector.length; i++) {
      // Deterministic, bounded pattern derived from the text hash and index.
      vector[i] = ((hash + i) % 7) / 7.0f;
    }
    return vector;
  }

  @Override
  public String writeWikiOutline(String prompt) {
    failIfUnavailable();
    prompts.add(prompt);
    recordServed(dev.alvo.pieria.model.slots.Slot.BIG);
    if (outlineReply == null) {
      throw new ModelUnavailableException("fake wiki outline is unavailable");
    }
    return outlineReply;
  }

  @Override
  public String writeWikiCuration(String prompt) {
    failIfUnavailable();
    prompts.add(prompt);
    recordServed(dev.alvo.pieria.model.slots.Slot.BIG);
    if (curationFailure) {
      throw new ModelUnavailableException("fake wiki curation is unavailable");
    }
    if (curationReply != null) {
      return curationReply;
    }
    int at = prompt.indexOf("Candidates (JSON):");
    var ids = new java.util.ArrayList<String>();
    var reply = new StringBuilder("{\"decisions\":[");
    if (at >= 0) {
      var candidates = new tools.jackson.databind.ObjectMapper().readTree(prompt.substring(at + 18).strip());
      for (var node : candidates) {
        ids.add(node.get("id").asString());
      }
    }
    for (int i = 0; i < ids.size(); i++) {
      reply.append(i == 0 ? "" : ",").append("{\"id\":\"").append(ids.get(i))
        .append("\",\"action\":\"topic\",\"reason\":\"fake\"}");
    }
    return reply.append("]}").toString();
  }

  @Override
  public String writeWikiArticle(String prompt, int maxTokens) {
    failIfUnavailable();
    prompts.add(prompt);
    int inFlight = articleCallsInFlight.incrementAndGet();
    try {
      synchronized (this) {
        maxConcurrentArticleCalls = Math.max(maxConcurrentArticleCalls, inFlight);
      }
      // Hold the call briefly so overlapping calls are observable.
      try {
        Thread.sleep(15);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      recordServed(dev.alvo.pieria.model.slots.Slot.BIG);
      String reply = articleReplies.pollFirst();
      if (reply == null) {
        reply = articleReply;
      }
      if (reply == null) {
        throw new ModelUnavailableException("fake wiki article is unavailable");
      }
      return reply;
    } finally {
      articleCallsInFlight.decrementAndGet();
    }
  }
}
