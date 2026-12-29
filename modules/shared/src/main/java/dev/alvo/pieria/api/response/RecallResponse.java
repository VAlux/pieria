package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * Result of a recall: the synthesized answer, the memories used as evidence, and any code-graph
 * evidence lines (precise symbol relations from the indexed source) that backed the answer. When
 * the request opted into debug, an optional {@link RecallDebug} block carries candidate provenance,
 * the deterministic temporal facts, and per-channel diagnostics. {@code answeredBy} names the model
 * that wrote the answer, and is omitted when no synthesis ran. {@code conflicts} warns of open
 * conflicts touching the returned memories, and {@code freshness} of what they rest on that changed
 * since a person accepted it. The conflicts, freshness, codeEvidence and debug blocks are omitted from the JSON when {@code null} so default responses stay concise.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RecallResponse(String answer, List<MemoryResponse> memories,
                             List<CodeEvidence> codeEvidence, RecallDebug debug, TemporalContext temporal,
                             Timings timings, List<MemorySource> sources, List<ChannelSummary> channels,
                             GeneratedBy answeredBy, List<ConflictResponse.Notice> conflicts,
                             List<DependencyResponse> freshness) {

  public record TemporalContext(Instant asOf, Instant knownAsOf, long snapshotSequence,
                                List<String> limitations) {}

  /**
   * Stage latencies in milliseconds. {@code retrieveMs} is analysis + embedding + channels;
   * {@code synthesizeMs} is temporal facts + the synthesis call; {@code rerankMs} is part of fusion.
   */
  public record Timings(long retrieveMs, long rerankMs, long synthesizeMs, long totalMs, long analysisMs,
                        long embeddingMs, long channelsMs, long fusionMs) {}

  /**
   * Which retrieval channels surfaced each returned memory, strongest contribution first, and, on a
   * recall that read a profile together with the profiles below it, which profile owns the memory.
   */
  public record MemorySource(String memoryId, int rank, List<String> channels,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String profile) {

    public MemorySource(String memoryId, int rank, List<String> channels) {
      this(memoryId, rank, channels, null);
    }
  }

  /** One channel's raw hits (before fusion) and latency for this recall. */
  public record ChannelSummary(String channel, int hits, long latencyMs, boolean failed) {}

  public RecallResponse(String answer, List<MemoryResponse> memories, List<CodeEvidence> codeEvidence, RecallDebug debug,
                        TemporalContext temporal) {
    this(answer, memories, codeEvidence, debug, temporal, null, null, null, null, null, null);
  }

  public RecallResponse(String answer, List<MemoryResponse> memories, List<CodeEvidence> codeEvidence, RecallDebug debug) {
    this(answer, memories, codeEvidence, debug, null);
  }

  /** Concise response (no code evidence, no debug block). */
  public RecallResponse(String answer, List<MemoryResponse> memories) {
    this(answer, memories, null, null);
  }

  /**
   * One code-graph fact used as synthesis evidence: {@code src --relation--> dst}.
   *
   * @param src        source symbol qualified name
   * @param srcPath    source symbol repo-relative path
   * @param relation   relation wire form, e.g. {@code "calls"}
   * @param dst        target qualified name, or the raw referenced name when unresolved
   * @param dstPath    target repo-relative path; null when the target is unresolved
   * @param confidence edge confidence wire form, e.g. {@code "resolved"}
   */
  public record CodeEvidence(String src, String srcPath, String relation,
                             String dst, String dstPath, String confidence) {
  }

  /**
   * Debug payload returned only when {@code debug=true} was requested.
   *
   * @param candidates    fused candidates with RRF score + channel provenance, in rank order
   * @param temporalFacts pre-computed temporal facts injected into synthesis (rendered)
   * @param channels      per-channel latency/hit/failure diagnostics
   * @param rerank        per-rerank-stage diagnostics, in the order the stages ran
   * @param selection     why clusters and originals were selected, deferred, or suppressed
   */
  public record RecallDebug(
    List<Provenance> candidates,
    List<String> temporalFacts,
    List<ChannelDiagnostic> channels,
    List<RerankDiagnostic> rerank,
    List<SelectionDecision> selection) {

    public record SelectionDecision(String id,String action,String reason,List<String> evidenceIds) {}

    /** One fused candidate's provenance: memory id, RRF score, and the channels that produced it. */
    public record Provenance(String id, double score, String source) {
    }

    /** Per-channel diagnostic: which channel, how long it took, how many hits, did it fail. */
    public record ChannelDiagnostic(String channel, long latencyMs, int hits, boolean failed) {
    }

    /**
     * Per-rerank-stage diagnostic. {@code fellBack} is the field to read when a rerank looks like
     * it did nothing: the stage declined to act and returned its input untouched, which is the
     * designed behaviour on every failure, timeout, and absent signal — and invisible from the
     * candidate list alone.
     */
    public record RerankDiagnostic(String stage, int input, int output, int dropped,
                                   long latencyMs, boolean fellBack) {
    }
  }
}
