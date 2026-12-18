package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

/**
 * Outward shape of a memory. The {@code type} is the canonical wire string; internal
 * profile ids are never exposed (the memory's own content-addressed id is fine). {@code profile}
 * names the profile that owns the memory; it is set only on a recall that read a profile together
 * with the profiles below it, and omitted otherwise. {@code citation} names the document the memory
 * came from; it is omitted for memories that did not come from a document.
 *
 * <p>This DTO lives in the shared HTTP contract module and intentionally has no dependency on the
 * daemon's domain types. The daemon maps its {@code Memory} into this shape via its own
 * {@code dev.alvo.pieria.api.MemoryResponses} helper.
 */
public record MemoryResponse(
  String id,
  String type,
  String content,
  String topicKey,
  String sessionId,
  boolean superseded,
  String payload,
  Instant createdAt,
  List<TemporalValidity> validity,
  List<RevisionResponse> assertions,
  @JsonInclude(JsonInclude.Include.NON_NULL) MemoryOrigin origin,
  @JsonInclude(JsonInclude.Include.NON_NULL) String profile,
  @JsonInclude(JsonInclude.Include.NON_NULL) Instant sleptAt,
  @JsonInclude(JsonInclude.Include.NON_NULL) String sleepRunId,
  @JsonInclude(JsonInclude.Include.NON_NULL) Citation citation,
  @JsonInclude(JsonInclude.Include.NON_NULL) List<DerivedSource> derivedFrom) {

  public MemoryResponse(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, Instant createdAt,
                        List<TemporalValidity> validity, List<RevisionResponse> assertions, MemoryOrigin origin,
                        String profile, Instant sleptAt, String sleepRunId, Citation citation) {
    this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin,
      profile, sleptAt, sleepRunId, citation, null);
  }

  public MemoryResponse(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, Instant createdAt,
                        List<TemporalValidity> validity, List<RevisionResponse> assertions, MemoryOrigin origin,
                        String profile, Instant sleptAt, String sleepRunId) {
    this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin,
      profile, sleptAt, sleepRunId, null);
  }

  public MemoryResponse(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, Instant createdAt,
                        List<TemporalValidity> validity, List<RevisionResponse> assertions, MemoryOrigin origin,
                        String profile) {
    this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin,
      profile, null, null);
  }

  public MemoryResponse(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, Instant createdAt,
                        List<TemporalValidity> validity, List<RevisionResponse> assertions, MemoryOrigin origin) {
    this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin, null);
  }

  public MemoryResponse(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, Instant createdAt,
                        List<TemporalValidity> validity, List<RevisionResponse> assertions) {
    this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, null);
  }

  public MemoryResponse(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, Instant createdAt) {
    this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, List.of(), List.of(), null);
  }

  public MemoryResponse withOrigin(MemoryOrigin memoryOrigin) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, memoryOrigin, profile, sleptAt, sleepRunId, citation, derivedFrom);
  }

  public MemoryResponse withAssertions(List<RevisionResponse> history) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, history, origin, profile, sleptAt, sleepRunId, citation, derivedFrom);
  }

  public MemoryResponse withValidity(List<TemporalValidity> segments) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, segments, assertions, origin, profile, sleptAt, sleepRunId, citation, derivedFrom);
  }

  /** This memory attributed to the profile that owns it. */
  public MemoryResponse withProfile(String owner) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin, owner, sleptAt, sleepRunId, citation, derivedFrom);
  }

  /** This memory stamped with when it last slept and the run that settled it. */
  public MemoryResponse withSleep(Instant slept, String runId) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin, profile, slept, runId, citation, derivedFrom);
  }

  /** This memory with the document citation read from its payload; null when it has none. */
  public MemoryResponse withCitation(Citation documentCitation) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin, profile, sleptAt, sleepRunId, documentCitation, derivedFrom);
  }

  /**
   * This memory with the outside sources it was derived from (a cluster synthesis); null or empty
   * leaves it without the field.
   */
  public MemoryResponse withDerivedFrom(List<DerivedSource> sources) {
    return new MemoryResponse(id, type, content, topicKey, sessionId, superseded, payload, createdAt, validity, assertions, origin, profile, sleptAt, sleepRunId, citation, sources == null || sources.isEmpty() ? null : sources);
  }

  /**
   * The untrusted label to print before this memory's content: its origin's, else the sources it was
   * derived from; null for the person's own memory.
   */
  public String renderLabel() {
    if (origin != null) {
      return origin.renderLabel();
    }
    if (derivedFrom == null || derivedFrom.isEmpty()) {
      return null;
    }
    return derivedFrom.stream().map(DerivedSource::renderLabel)
      .collect(java.util.stream.Collectors.joining(", ", "derived from: ", ""));
  }
}
