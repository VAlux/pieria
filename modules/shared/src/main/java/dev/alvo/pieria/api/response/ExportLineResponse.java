package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * One line of an NDJSON profile export. {@code createdAt} is pre-stringified (not an
 * {@code Instant}) so export serialization does not depend on a jsr310 module being registered
 * on the injected {@code ObjectMapper}.
 */
public record ExportLineResponse(String profileName, ExportMemory memory, List<RevisionResponse> revisions, List<TemporalValidity> validityHistory) {
  public ExportLineResponse(String profileName, ExportMemory memory) { this(profileName, memory, List.of(), List.of()); }
  public ExportLineResponse withRevisions(List<RevisionResponse> history) { return new ExportLineResponse(profileName, memory, history, validityHistory); }

  public ExportLineResponse withValidityHistory(List<TemporalValidity> segments) {
    return new ExportLineResponse(profileName, memory, revisions, segments);
  }

  /** This line's memory stamped with when it last slept and the run that settled it. */
  public ExportLineResponse withSleep(String sleptAt, String sleepRunId) {
    return new ExportLineResponse(profileName, memory.withSleep(sleptAt, sleepRunId), revisions, validityHistory);
  }

  /** This line's memory carrying the importance judgements made about it. */
  public ExportLineResponse withAttention(ExportAttention attention) {
    return new ExportLineResponse(profileName, memory.withAttention(attention), revisions, validityHistory);
  }

  /**
   * What matters about a memory: the importance and date in force (the person's corrections over the
   * model's judgement), the reason, and who decided each.
   *
   * @param importanceSetBy who set the importance: {@code model}, {@code rule} or {@code person}
   * @param anchor          the date the memory is about; null when it has none
   * @param reason          the model's reason; null when only the person corrected it
   * @param dismissedAt     when the person dismissed it; null when they did not
   * @param assessedAt      when the model or rule judged it; null when it was never assessed
   */
  public record ExportAttention(String importance, String importanceSetBy, NowResponse.AnchorView anchor,
                                String reason, boolean pinned, String dismissedAt, String assessedAt) {
  }

  public record ExportMemory(
    String id,
    String type,
    String content,
    String topicKey,
    String sessionId,
    boolean superseded,
    String payload,
    String createdAt,
    @JsonInclude(JsonInclude.Include.NON_NULL) String sleptAt,
    @JsonInclude(JsonInclude.Include.NON_NULL) String sleepRunId,
    @JsonInclude(JsonInclude.Include.NON_NULL) ExportAttention attention) {

    public ExportMemory(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, String createdAt) {
      this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, null, null, null);
    }

    public ExportMemory(String id, String type, String content, String topicKey, String sessionId,
                        boolean superseded, String payload, String createdAt, String sleptAt, String sleepRunId) {
      this(id, type, content, topicKey, sessionId, superseded, payload, createdAt, sleptAt, sleepRunId, null);
    }

    public ExportMemory withSleep(String slept, String runId) {
      return new ExportMemory(id, type, content, topicKey, sessionId, superseded, payload, createdAt, slept, runId,
        attention);
    }

    public ExportMemory withAttention(ExportAttention judged) {
      return new ExportMemory(id, type, content, topicKey, sessionId, superseded, payload, createdAt, sleptAt,
        sleepRunId, judged);
    }
  }
}
