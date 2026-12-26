package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.model.slots.ServedBy;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Value types shared by the wiki v2 pipeline. */
public final class WikiData {

  private WikiData() {}

  /** An entity with an edge to at least one eligible memory. */
  public record EntityStat(String entityId, String name, String type, Set<String> memoryIds) {}

  /** An active cluster and the memories it groups. */
  public record ClusterStat(
      String clusterId, String title, String synthesisId, Set<String> memoryIds) {}

  public enum Kind {
    ENTITY,
    CLUSTER,
    CODE,
    HOME;

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  public enum State {
    PAGE,
    GLOSSARY,
    HIDDEN;

    public String wire() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * A resolved wiki subject; {@code signature} changes only when members or syntheses change. {@code title} is what
   * the wiki shows, the curated title once a decision renamed it; {@code name} is the resolver's raw title, never
   * curated.
   */
  public record Subject(
      String id,
      Kind kind,
      String title,
      String name,
      List<String> aliases,
      String entityType,
      List<String> entityIds,
      List<String> clusterIds,
      List<String> synthesisIds,
      Set<String> memoryIds,
      int support,
      double prior,
      int places,
      double share,
      State state,
      String parentId,
      String signature) {}

  /** A candidate topic's nearest other candidate, by centred cosine similarity (two decimals). */
  public record Neighbour(String id, String title, double similarity) {}

  /** A memory excerpt shown with a candidate; {@code source} is the outside source label, null for the person's own. */
  public record Sample(String content, String source) {}

  /** The evidence a curation prompt carries for one candidate. */
  public record Hint(String id, List<Neighbour> neighbours, List<Sample> samples) {}

  /**
   * A stored curation decision. {@code action} is {@code topic}, {@code merge}, {@code child} or {@code drop};
   * {@code intoId} names the target of a merge or child.
   */
  public record Decision(
      String subjectId,
      String action,
      String title,
      String intoId,
      String reason,
      int support,
      String namesHash,
      Instant decidedAt,
      ServedBy generatedBy) {}

  /** A memory read for sampling; {@code source} is the rendered outside-source label, null for the person's own. */
  public record SampleMemory(String id, String content, Instant createdAt, String source) {}

  /** One outline section; nesting is at most two deep. */
  public record Section(String title, List<String> subjectIds, List<Section> sections) {}

  /**
   * The profile's navigation. {@code source} is {@code model} or {@code fallback}; {@code
   * generatedBy} is null for a fallback outline.
   */
  public record Outline(
      List<Section> sections,
      Set<String> pageIds,
      String source,
      ServedBy generatedBy,
      Instant createdAt) {}

  /** When an evidence item held, without its assertion provenance. */
  public record Validity(Instant validFrom, Instant validTo) {

    public static List<Validity> of(List<TemporalValidity> segments) {
      return segments.stream().map(v -> new Validity(v.validFrom(), v.validTo())).toList();
    }
  }

  /**
   * An evidence item as the model sees it and as an article stores it: the memory id is kept for citations
   * and forgetting, the validity only as dates. {@code origin} is {@code direct}, {@code recall}, {@code past}
   * or {@code conflict} (the other side of a dispute on another item).
   * {@code source} is the outside source the memory came from, past values included; null for the person's own.
   */
  public record EvidenceItem(
      String ref,
      String memoryId,
      String content,
      String type,
      String origin,
      List<Validity> validity,
      MemoryOrigin source) {}

  /**
   * The newest stored article of a subject, without its body or evidence: enough to tell whether it is
   * current. {@code suppressed} when a memory it was written from has been forgotten, or it states a dispute that is no
   * longer open or has a side it may no longer show. {@code outdated} when the open disputes on the memories it was
   * written from are not the ones it states.
   */
  public record ArticleHead(String subjectSignature, boolean suppressed, boolean outdated, ServedBy generatedBy) {

    /** Written from {@code signature}, and still right about the disputes on its evidence. */
    public boolean current(String signature) {
      return !suppressed && !outdated && subjectSignature.equals(signature);
    }
  }

  /** A written article and the subject signature it was written from. */
  public record Article(
      String id,
      String subjectId,
      String body,
      List<EvidenceItem> evidence,
      String subjectSignature,
      ServedBy generatedBy,
      Instant createdAt) {}

  /**
   * An ended, never-forgotten value of a keyed fact, with the validity segments that ended. {@code source} is the
   * outside source it came from; null for the person's own.
   */
  public record PastValue(
      String memoryId, String content, String type, List<TemporalValidity> validity, MemoryOrigin source) {}

  /** One page subject as the outline model sees it. */
  public record OutlineEntry(
      String id,
      String title,
      String kind,
      int support,
      List<String> aliases,
      List<String> related,
      String sample) {}

  /** A wiki input memory visible at a snapshot, with the validity segments selected there. */
  public record VisibleMemory(Memory memory, List<TemporalValidity> validity) {}

  /** A page or glossary entry an article may link or mention. */
  public record LinkTarget(String id, String title) {}

  /** A cluster synthesis claim whose every supporting memory is in the evidence, cited by its refs. */
  public record ClusterClaim(String text, List<String> refs) {}

  /** An open dispute between two evidence items, by their refs. */
  public record Conflict(String versionId, String reason, List<String> refs) {}

  /**
   * Everything one article prompt is rendered from; {@code evidence} refs run E1..En in order, and both sides of every
   * open dispute on an item are among them.
   */
  public record ArticleInput(
      Subject subject,
      List<EvidenceItem> evidence,
      List<String> temporalFacts,
      List<ClusterClaim> claims,
      List<Conflict> conflicts,
      List<LinkTarget> links,
      List<LinkTarget> glossary,
      int outputTokens) {}

  /** The outline after a refresh; {@code action} is {@code model}, {@code fallback} or {@code kept}. */
  public record Refreshed(Outline outline, String action) {}
}
