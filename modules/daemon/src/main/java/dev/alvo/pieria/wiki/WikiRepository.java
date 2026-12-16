package dev.alvo.pieria.wiki;

import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.wiki.WikiData.Article;
import dev.alvo.pieria.wiki.WikiData.ClusterStat;
import dev.alvo.pieria.wiki.WikiData.EntityStat;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.PastValue;
import dev.alvo.pieria.wiki.WikiData.Subject;
import dev.alvo.pieria.wiki.WikiData.VisibleMemory;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Transaction-bound wiki storage, reached only through MemoryStore. Evidence reads see only the
 * profile's own visible memories at the given snapshot, never harvested, cluster, task, trace or
 * code-summary memories.
 */
public interface WikiRepository {

  /** Entities with an edge to at least one eligible memory, with those memories. */
  List<EntityStat> entityStats(String profileId, TemporalSnapshot s);

  /** Active clusters with their eligible original memories and current synthesis id. */
  List<ClusterStat> clusterStats(String profileId, TemporalSnapshot s);

  /** The resolved subjects, by centrality descending, then id. */
  List<Subject> subjects(String profileId);

  Optional<Subject> subject(String profileId, String id);

  /** Replaces the profile's whole subject set, its memory index and its search index. */
  void replaceSubjects(String profileId, List<Subject> subjects, Instant resolvedAt);

  /** When the subjects were last resolved; null if never. */
  Instant resolvedAt(String profileId);

  Optional<Outline> outline(String profileId);

  void saveOutline(String profileId, Outline outline);

  /** The subject's newest article, empty when none exists or the newest one is suppressed. */
  Optional<Article> currentArticle(String profileId, String subjectId);

  /** Stores the article and a citation for every evidence memory. */
  void saveArticle(String profileId, Article article);

  /** Subject ids matching an FTS5 MATCH expression over titles and aliases. */
  List<String> searchSubjects(String profileId, String ftsMatch, int limit);

  /** For each memory id that belongs to a subject, the ids of its subjects. */
  Map<String, List<String>> subjectsForMemories(String profileId, Collection<String> memoryIds);

  /** Ended values of the memory's fact group, newest ended first, at most {@code limit}. */
  List<PastValue> pastValues(String profileId, String memoryId, TemporalSnapshot s, int limit);

  /**
   * Those of {@code memoryIds} that are this profile's own wiki inputs visible at the snapshot, each with
   * its selected validity, by id. Forgotten, ended, harvested, child-profile and excluded memories are absent.
   */
  List<VisibleMemory> visible(String profileId, Collection<String> memoryIds, TemporalSnapshot s);
}
