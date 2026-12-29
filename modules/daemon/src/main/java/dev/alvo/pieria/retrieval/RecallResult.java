package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.retrieval.model.GraphEvidence;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.TemporalFact;

import java.util.List;

/**
 * Outcome of a recall (steps 7-10): the synthesized answer, the fused candidates that were
 * used as evidence (carrying RRF score + channel provenance), the deterministic temporal facts
 * injected into synthesis, the ephemeral code-graph evidence lines, and optional per-channel
 * diagnostics (present only when debug was requested). Keeps the controller decoupled from the
 * multi-channel retrieval internals.
 *
 * @param answer        synthesized natural-language answer
 * @param candidates    fused, ranked candidates (RRF score + source)
 * @param temporalFacts pre-computed temporal facts handed to synthesis
 * @param graphEvidence code-graph edge evidence handed to synthesis (never fused, never stored)
 * @param diagnostics   per-channel diagnostics, or {@code null} when not requested
 * @param timings       how long each stage took; {@code null} when nothing ran (unknown profile)
 * @param channels      per-channel hits and latency, always collected (cheap), unlike {@code diagnostics}
 * @param answeredBy    the member of the big slot that wrote {@code answer}; {@code null} when no synthesis ran
 * @param disputes      open disputes touching the candidates, with both sides readable by this recall
 * @param dependencies  what the candidates rest on, changed or not; no model is shown it
 */
public record RecallResult(
  String answer,
  List<RecallCandidate> candidates,
  List<TemporalFact> temporalFacts,
  List<GraphEvidence> graphEvidence,
  RetrievalDiagnostics diagnostics,
  TemporalSnapshot snapshot,
  RecallTimings timings,
  List<RetrievalDiagnostics.ChannelDiagnostics> channels,
  ServedBy answeredBy,
  List<Dispute.Notice> disputes,
  List<Dependency> dependencies) {

  public RecallResult(String answer, List<RecallCandidate> candidates, List<TemporalFact> facts,
                      List<GraphEvidence> evidence, RetrievalDiagnostics diagnostics) {
    this(answer, candidates, facts, evidence, diagnostics, null);
  }

  public RecallResult(String answer, List<RecallCandidate> candidates, List<TemporalFact> facts,
                      List<GraphEvidence> evidence, RetrievalDiagnostics diagnostics, TemporalSnapshot snapshot) {
    this(answer, candidates, facts, evidence, diagnostics, snapshot, null, List.of(), null, List.of(), List.of());
  }

  public RecallResult {
    candidates = candidates == null ? List.of() : List.copyOf(candidates);
    temporalFacts = temporalFacts == null ? List.of() : List.copyOf(temporalFacts);
    graphEvidence = graphEvidence == null ? List.of() : List.copyOf(graphEvidence);
    channels = channels == null ? List.of() : List.copyOf(channels);
    disputes = disputes == null ? List.of() : List.copyOf(disputes);
    dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
  }

  /**
   * An empty result: no answer, no candidates, no evidence — e.g. recall against an unknown profile.
   */
  public static RecallResult empty() {
    return new RecallResult(null, List.of(), List.of(), List.of(), null);
  }

  /**
   * The evidence memories in fused rank order (convenience for the concise API response).
   */
  public List<Memory> memories() {
    return candidates.stream().map(RecallCandidate::memory).toList();
  }
}
