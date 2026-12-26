package dev.alvo.pieria.model;

import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.IngestOrigin;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.importance.AssessmentItem;
import dev.alvo.pieria.importance.ModelJudgement;
import dev.alvo.pieria.ingestion.model.Chunk;
import dev.alvo.pieria.ingestion.model.Classification;
import dev.alvo.pieria.ingestion.model.UnifiedCandidate;
import dev.alvo.pieria.ingestion.model.VerificationResult;
import dev.alvo.pieria.ingestion.trace.TraceRecipe;
import dev.alvo.pieria.retrieval.model.GraphEvidence;
import dev.alvo.pieria.retrieval.model.QueryAnalysis;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.RerankLabel;
import dev.alvo.pieria.retrieval.model.TemporalFact;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Provider-agnostic access to chat + embedding models, backed by Spring AI.
 * Two tiers: a small/fast model for structured stages and a large
 * model for synthesis only. Implementations that cannot reach the model must throw
 * {@link ModelUnavailableException} so the API can map it to 503.
 */
public interface ModelGateway {
  /** One big-slot call that groups the wiki's page subjects into an outline; returns the raw reply. */
  default String writeWikiOutline(String prompt) {
    throw new UnsupportedOperationException("Wiki outline unavailable");
  }

  /** One big-slot call that decides which wiki topic candidates become pages; returns the raw reply. */
  default String writeWikiCuration(String prompt) {
    throw new UnsupportedOperationException("Wiki curation unavailable");
  }

  /** One big-slot call that writes one wiki article within {@code maxTokens}; returns the raw reply. */
  default String writeWikiArticle(String prompt, int maxTokens) {
    throw new UnsupportedOperationException("Wiki article unavailable");
  }

  /** Large-model cluster synthesis. Citation IDs refer to original memory IDs in the input. */
  default dev.alvo.pieria.cluster.ClusterModelInput.Draft synthesizeCluster(
      dev.alvo.pieria.cluster.ClusterModelInput input) {
    throw new UnsupportedOperationException("Cluster synthesis unavailable");
  }

  /** Small-model grounding check over one claim and its cited original evidence. */
  default boolean validateClusterClaim(String claim, List<dev.alvo.pieria.cluster.ClusterRepository.Evidence> cited) {
    return false;
  }

  default boolean validateClusterGroup(String title, String scope,
      List<dev.alvo.pieria.cluster.ClusterRepository.Evidence> evidence) {
    return false;
  }

  default boolean validateClusterCoverage(dev.alvo.pieria.cluster.ClusterRepository.Evidence original, String claim) {
    return false;
  }

  default List<ConflictDecision> classifyConflicts(String incoming,
      List<RevisionResponse> candidates) {
    return List.of();
  }


  /**
   * Unified extraction: one small-model call per chunk that extracts candidate memories
   * <em>with</em> their classification (type, topic key, interrogative queries, payload) in a single
   * structured output — broad statements and concrete values alike. This is the only extraction
   * stage; candidates still go through verification, and a {@code CORRECT} verdict re-classifies
   * the corrected content via {@link #classify}.
   */
  default List<UnifiedCandidate> extractUnified(Chunk chunk) {
    throw new UnsupportedOperationException("extractUnified(Chunk) not implemented");
  }

  /**
   * As {@link #extractUnified(Chunk)}, telling the extractor the chunk is third-party data when
   * {@code origin} is non-null.
   */
  default List<UnifiedCandidate> extractUnified(Chunk chunk, IngestOrigin origin) {
    return extractUnified(chunk);
  }

  /**
   * Verification: check one extracted candidate's content against the source transcript,
   * returning a pass/correct/drop verdict (with corrected content when applicable).
   */
  default VerificationResult verify(String content, String transcript) {
    throw new UnsupportedOperationException("verify(...) not implemented");
  }

  /**
   * Batch verification: verify every candidate content of a single chunk against the shared source
   * {@code transcript} in one model call, returning verdicts aligned 1:1 with {@code contents} (same
   * order, same size). This sends the transcript once instead of re-sending it per candidate, which is
   * the dominant cost of the verify phase. The default delegates to per-content {@link #verify} so
   * stubs and gateways without batch support keep working; production implementations override with a
   * single batched call and must fall back to per-content verification on any batch parse failure.
   */
  default List<VerificationResult> verifyAll(List<String> contents, String transcript) {
    if (contents == null || contents.isEmpty()) {
      return List.of();
    }
    List<VerificationResult> results = new ArrayList<>(contents.size());
    for (String content : contents) {
      results.add(verify(content, transcript));
    }
    return results;
  }

  /**
   * Classification and enrichment: assign a type, a normalized topic key for
   * keyed types, and 3-5 interrogative search queries for the given verified content.
   */
  default Classification classify(String content) {
    throw new UnsupportedOperationException("classify(...) not implemented");
  }

  /**
   * Batch classification: classify several verified contents in one model call, returning results
   * aligned 1:1 with {@code contents} (same order, same size). The default delegates to per-content
   * {@link #classify} so stubs keep working; production implementations override with a single
   * batched call and must fall back to per-content classification on any batch parse failure.
   */
  default List<Classification> classifyAll(List<String> contents) {
    if (contents == null || contents.isEmpty()) {
      return List.of();
    }
    List<Classification> results = new ArrayList<>(contents.size());
    for (String content : contents) {
      results.add(classify(content));
    }
    return results;
  }

  /**
   * Graph extraction: from one verified memory's content, extract entities and
   * {@code (source, relation, target)} triples grounded in that content, for the relationship graph.
   * Runs on the small/fast model. This pass is additive and degradable — implementations should
   * return {@link GraphFragment#empty()} on empty/parse failure rather than throwing, and callers
   * must treat any failure as "store the memory without a graph". The default returns an empty
   * fragment so stubs/gateways without graph support keep working.
   */
  default GraphFragment extractGraph(String content) {
    return GraphFragment.empty();
  }

  /**
   * Batch graph extraction: extract a {@link GraphFragment} for several verified contents in one model
   * call, returning fragments aligned 1:1 with {@code contents} (same order, same size). Like
   * {@link #extractGraph} this pass is additive and degradable — the default catches per-content
   * failures and substitutes {@link GraphFragment#empty()} so one bad item never loses the others, and
   * production implementations override with a single batched call that falls back to per-content
   * extraction on a batch parse failure. Callers should still treat any empty fragment as
   * "store the memory without a graph".
   */
  default List<GraphFragment> extractGraphAll(List<String> contents) {
    if (contents == null || contents.isEmpty()) {
      return List.of();
    }
    List<GraphFragment> results = new ArrayList<>(contents.size());
    for (String content : contents) {
      try {
        results.add(extractGraph(content));
      } catch (RuntimeException e) {
        results.add(GraphFragment.empty());
      }
    }
    return results;
  }

  /**
   * Trace recipe extraction: from an ordered log of tool calls and their outcomes, derive durable
   * procedural statements — "tests here are run with X", "Y fails with Z; the fix is W". Runs on
   * the small/fast model.
   *
   * <p>This is the only stage of the trace path that consults a model. Outcome events are built
   * deterministically in Java, because a trace already states the command and the exit code and
   * there is nothing to infer.
   *
   * <p>Additive and degradable, like {@link #extractGraph}: the default returns an empty list so
   * stubs and gateways without trace support keep working, and callers must treat any failure as
   * "store the events without recipes".
   */
  default List<TraceRecipe> extractTraceRecipes(String traceLog) {
    return List.of();
  }

  /**
   * Recall query analysis: turn a raw recall query into ranked
   * candidate topic keys (for the exact-key channel), FTS keyword terms expanded with synonyms,
   * and a single HyDE declarative statement (a hypothetical one-sentence answer for the HyDE
   * vector channel). Runs on the small/fast model. Implementations must throw
   * {@link ModelUnavailableException} on provider failure; callers decide whether to fall back to
   * a deterministic analyzer.
   */
  default QueryAnalysis analyzeQuery(String query) {
    throw new UnsupportedOperationException("analyzeQuery(...) not implemented");
  }

  /**
   * Rerank: label each candidate's relevance to {@code query}, in one batched call on the
   * small/fast model tier. Never the large synthesis model.
   *
   * <p>Additive and degradable, like {@link #extractGraph}: the default returns an empty list —
   * "no signal" — so stubs and gateways without rerank support keep working, and callers must treat
   * that as "leave the fused order alone".
   *
   * <p>A non-empty result MUST be aligned 1:1 with {@code contents} (same order, same size).
   * Callers treat any other size as failure and fall back, for the same reason
   * {@link #embedAll} must not return a short list: a label attached to the wrong candidate is a
   * silent wrong drop with nothing to signal it happened.
   */
  default List<RerankLabel> rerankCandidates(String query, List<String> contents) {
    return List.of();
  }

  /**
   * Judge how much each memory matters and whether it carries a date that makes it time-sensitive
   * (small model). {@code priorities} is the person's own statement of what matters, possibly
   * empty. The answer is either {@code List.of()}, meaning no answer: the call failed, which says
   * nothing about the memories; or aligned 1:1 with {@code items}, with {@code null} for each item
   * the reply did not answer usably. The default has no model to ask and so gives no answer.
   */
  default List<ModelJudgement> assessImportance(List<String> priorities, List<AssessmentItem> items) {
    return List.of();
  }

  /**
   * Synthesize a natural-language answer to {@code query} from the top recall candidates (large model).
   */
  String synthesizeRecall(String query, List<RecallCandidate> candidates);

  /**
   * Synthesis: synthesize an answer from the fused candidates,
   * with pre-computed deterministic {@code temporalFacts} injected into the prompt (the model is
   * never asked to do date arithmetic). Implementations should require the answer to state when the
   * memory evidence is insufficient. The default ignores temporal facts and delegates to the
   * two-argument form so existing implementations keep working.
   */
  default String synthesizeRecall(String query, List<RecallCandidate> candidates,
                                  List<TemporalFact> temporalFacts) {
    return synthesizeRecall(query, candidates);
  }

  /**
   * Synthesis with both the deterministic {@code temporalFacts} and the ephemeral code-graph
   * {@code graphEvidence} (rendered edge rows) injected into the prompt as ground truth. The
   * default ignores the evidence and delegates to the three-argument form so existing
   * implementations keep working.
   */
  default String synthesizeRecall(String query, List<RecallCandidate> candidates,
                                  List<TemporalFact> temporalFacts, List<GraphEvidence> graphEvidence) {
    return synthesizeRecall(query, candidates, temporalFacts);
  }

  /**
   * Synthesis that also states the open {@code disputes} touching the candidates, both sides of each. With none, the
   * prompt is exactly that of the four-argument form, to which the default delegates.
   */
  default String synthesizeRecall(String query, List<RecallCandidate> candidates, List<TemporalFact> temporalFacts,
                                  List<GraphEvidence> graphEvidence, List<Dispute> disputes) {
    return synthesizeRecall(query, candidates, temporalFacts, graphEvidence);
  }

  /**
   * Judge {@code actualAnswer} against {@code expectedAnswer} for the given {@code question}. The
   * default falls back to case-insensitive exact match so test stubs and CI gateways that don't
   * implement this keep working without a live model.
   */
  default AnswerVerdict judgeAnswer(String question, String expectedAnswer, String actualAnswer) {
    if (actualAnswer == null || actualAnswer.isBlank()) {
      return AnswerVerdict.ABSTAINED;
    }
    return expectedAnswer != null && expectedAnswer.strip().equalsIgnoreCase(actualAnswer.strip())
      ? AnswerVerdict.CORRECT
      : AnswerVerdict.WRONG;
  }

  /**
   * Judge whether {@code evidence} contains the information needed to answer {@code question} with
   * {@code expectedAnswer} — regardless of phrasing, and without requiring any single item to state
   * it outright. Used by the benchmark to separate "the fact was never stored" from "it was stored
   * but not retrieved" from "it was retrieved but answered badly". The default falls back to
   * case-insensitive substring containment so stubs keep working without a live model.
   */
  default boolean judgeEvidenceSupport(String question, String expectedAnswer, List<String> evidence) {
    if (expectedAnswer == null || expectedAnswer.isBlank() || evidence == null) {
      return false;
    }
    String needle = expectedAnswer.strip().toLowerCase(Locale.ROOT);
    return evidence.stream()
      .filter(Objects::nonNull)
      .anyMatch(item -> item.toLowerCase(Locale.ROOT).contains(needle));
  }

  /**
   * Write one interpretive code-narrative summary (plain prose, no JSON) on the synthesis (large)
   * model. Implementations must throw {@link ModelUnavailableException} on provider failure.
   */
  default String summarizeCode(CodeSummaryInput input) {
    throw new UnsupportedOperationException("summarizeCode(...) not implemented");
  }

  /**
   * Embed text for vector search. Defined now so config/contracts are stable.
   */
  float[] embed(String text);

  /**
   * Embed a batch of texts in as few provider round trips as the implementation can manage. A local
   * single-GPU provider is round-trip bound, so collapsing N embeddings into one call is worth far
   * more than shrinking each one.
   *
   * <p>The returned list has exactly {@code texts.size()} entries, index-aligned with the input: the
   * vector at position {@code i} is the embedding of {@code texts.get(i)}. Implementations must
   * throw {@link ModelUnavailableException} rather than return a short or misaligned list — a vector
   * attached to the wrong memory is silent retrieval corruption with nothing to signal it happened.
   *
   * <p>The default embeds one text at a time, which keeps implementations that only know how to do
   * that working unchanged.
   */
  default List<float[]> embedAll(List<String> texts) {
    return texts.stream().map(this::embed).toList();
  }

  /**
   * Lightweight provider reachability probe for {@code /pieria-health}. Must NOT invoke a model or
   * generate tokens. The default returns {@code false} (configured but status unknown) so existing
   * test stubs ({@code FakeModelGateway}, {@code StubModelGateway}) compile without modification.
   * Production implementations should override with a cheap network check (e.g. HTTP HEAD on the
   * provider base URL). Never leak provider hostnames or secrets through the health response.
   */
  default boolean isModelProviderReachable() {
    return false;
  }

  /**
   * Whether the small (extraction) model can be called right now, judged without invoking a model or
   * generating tokens: the provider answers <em>and</em> serves the configured extraction model.
   * Stronger than {@link #isModelProviderReachable()}, which any HTTP answer satisfies: a provider
   * that is up but has not pulled the model, or that rejects the API key, passes reachability while
   * every call fails and the degradable stages ({@link #extractGraphAll}, {@link #classifyConflicts})
   * answer "nothing found". Work that marks memories as done on the strength of those answers checks
   * this instead. The default delegates to {@link #isModelProviderReachable()}, so stubs keep working.
   */
  default boolean isExtractionModelUsable() {
    return isModelProviderReachable();
  }

  /**
   * The configured small (extraction) model's name, for messages that tell the user what
   * {@link #isExtractionModelUsable()} looked for; {@code null} when there is none to name.
   */
  default String extractionModelName() {
    return null;
  }

  /**
   * Report the model names the provider currently has available (e.g. the {@code data[].id} values
   * returned by the OpenAI-compatible {@code /v1/models}). Used only for LOG-ONLY first-run guidance about which configured
   * models are missing; this method MUST NOT invoke a model, generate tokens, or trigger any
   * download. The default returns an empty set so existing stubs ({@code FakeModelGateway},
   * {@code StubModelGateway}) compile unchanged and callers degrade gracefully when the provider is
   * unreachable. Implementations must never throw; on any IO failure return an empty set.
   */
  default Set<String> availableModels() {
    return Set.of();
  }

  /**
   * How a synthesized answer compares to the expected one. Declining to answer is deliberately kept
   * distinct from answering wrongly: for a memory layer, refusing to assert a fact that was never
   * stored is correct behaviour, while asserting a wrong one is a hallucination. Collapsing the two
   * hides which of the two a regression actually is.
   */
  enum AnswerVerdict {
    /**
     * Conveys the expected answer.
     */
    CORRECT,
    /**
     * Asserts something, but not the expected answer.
     */
    WRONG,
    /**
     * Declines to answer / reports insufficient memory evidence.
     */
    ABSTAINED
  }

  /**
   * The three cumulative levels of the code narrative layer (see {@code CodeSummarizationService}).
   */
  enum CodeSummaryLevel {FILE, MODULE, ARCHITECTURE}

  /**
   * Level-discriminated input for {@link #summarizeCode}; fields not meaningful for a level are
   * null/empty.
   *
   * @param level          which summary to write
   * @param subjectPath    file path (FILE), module path (MODULE), or repo/profile name (ARCHITECTURE)
   * @param language       source language (FILE only)
   * @param outlines       symbol-outline evidence: the file's outline (FILE), member-file outlines
   *                       (MODULE), or module member listings (ARCHITECTURE fallback)
   * @param childSummaries lower-level summaries feeding this one: file summaries (MODULE) or module
   *                       summaries (ARCHITECTURE); empty when the lower level is not generated
   * @param source         truncated file source text (FILE only)
   */
  record CodeSummaryInput(CodeSummaryLevel level,
                          String subjectPath,
                          String language,
                          List<String> outlines,
                          List<String> childSummaries,
                          String source) {

    public CodeSummaryInput {
      outlines = outlines == null ? List.of() : List.copyOf(outlines);
      childSummaries = childSummaries == null ? List.of() : List.copyOf(childSummaries);
    }
  }
}
