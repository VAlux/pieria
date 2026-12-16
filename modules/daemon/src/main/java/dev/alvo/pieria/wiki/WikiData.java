package dev.alvo.pieria.wiki;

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

  /** A resolved wiki subject; {@code signature} changes only when members or syntheses change. */
  public record Subject(
      String id,
      Kind kind,
      String title,
      List<String> aliases,
      String entityType,
      List<String> entityIds,
      List<String> clusterIds,
      List<String> synthesisIds,
      Set<String> memoryIds,
      int support,
      double centrality,
      State state,
      String parentId,
      String signature) {}
}
