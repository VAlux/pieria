package dev.alvo.pieria.wiki;

import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.wiki.WikiData.Article;
import dev.alvo.pieria.wiki.WikiData.ArticleHead;
import dev.alvo.pieria.wiki.WikiData.ClusterStat;
import dev.alvo.pieria.wiki.WikiData.Decision;
import dev.alvo.pieria.wiki.WikiData.EntityStat;
import dev.alvo.pieria.wiki.WikiData.Outline;
import dev.alvo.pieria.wiki.WikiData.PastValue;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import dev.alvo.pieria.wiki.WikiData.VisibleMemory;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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

  /** The resolved subjects, by prior descending, then id. */
  List<Subject> subjects(String profileId);

  Optional<Subject> subject(String profileId, String id);

  /** The page subjects with their memories, by prior descending, then id. */
  List<Subject> pages(String profileId);

  /** Each page subject's id and signature, without reading memberships. */
  Map<String, String> pageSignatures(String profileId);

  /** How many subjects are in each state; a state with none is absent. */
  Map<State, Integer> stateCounts(String profileId);

  /** The glossary subjects whose parent is {@code parentId}, by prior descending, then id. */
  List<Subject> glossary(String profileId, String parentId);

  /**
   * Replaces the profile's whole subject set, its memory index and its search index, and drops the
   * articles of subjects that no longer exist (Home's excepted). An unchanged set only restamps
   * {@code resolvedAt}.
   */
  void replaceSubjects(String profileId, List<Subject> subjects, Instant resolvedAt);

  /** When the subjects were last resolved; null if never. */
  Instant resolvedAt(String profileId);

  Optional<Outline> outline(String profileId);

  void saveOutline(String profileId, Outline outline);

  /** The subject's newest article, empty when none exists or the newest one is suppressed. */
  Optional<Article> currentArticle(String profileId, String subjectId);

  /** The newest stored article of each subject that has one, by subject id; suppressed ones included. */
  Map<String, ArticleHead> articleHeads(String profileId);

  /**
   * Stores the article as its subject's only one, replacing the earlier ones, with a citation row for every
   * memory in its evidence and in {@code consulted} (every memory the model was shown), so that forgetting
   * any of them suppresses it.
   */
  default void saveArticle(String profileId, Article article, Collection<String> consulted) {
    saveArticle(profileId, article, consulted, List.of());
  }

  /** {@link #saveArticle(String, Article, Collection)} for an article that states disputes, by their version ids. */
  void saveArticle(String profileId, Article article, Collection<String> consulted, Collection<String> disputeVersions);

  /** The open disputes touching {@code memoryIds} at the snapshot, with both sides wiki inputs; null is now. */
  List<Dispute> disputes(String profileId, Collection<String> memoryIds, TemporalSnapshot s);

  /** The open disputes on the memories article {@code articleId} was written from, now. */
  List<Dispute.Notice> articleDisputes(String profileId, String articleId);

  /** Subject ids matching an FTS5 MATCH expression over titles and aliases. */
  List<String> searchSubjects(String profileId, String ftsMatch, int limit);

  /** For each memory id that belongs to a subject, the ids of its subjects. */
  Map<String, List<String>> subjectsForMemories(String profileId, Collection<String> memoryIds);

  /** Memory id to session id for those of {@code memoryIds} that have a session; the others are omitted. */
  Map<String, String> sessions(String profileId, Collection<String> memoryIds);

  /** How many of the profile's memories are wiki inputs visible at the snapshot. */
  int eligibleMemoryCount(String profileId, TemporalSnapshot s);

  /**
   * Eligible memory ids sorted by id, taking every {@code ceil(count/n)}-th, so at most {@code n}; an even
   * spread of the profile used to estimate its mean embedding.
   */
  List<String> profileSampleIds(String profileId, TemporalSnapshot s, int n);

  /** Creation time of each of {@code ids} that is one of the profile's memories; the others are absent. */
  Map<String, Instant> createdAt(String profileId, Collection<String> ids);

  /** The profile's memories among {@code ids} that exist, with the label of their outside source if any. */
  Map<String, WikiData.SampleMemory> sampleMemories(String profileId, Collection<String> ids);

  /** The ids of the outside sources switched on for synthesis in the profile. */
  Set<String> synthesisSources(String profileId);

  /** Ended values of the memory's fact group, newest ended first, at most {@code limit}. */
  List<PastValue> pastValues(String profileId, String memoryId, TemporalSnapshot s, int limit);

  /**
   * Those of {@code memoryIds} that are this profile's own wiki inputs visible at the snapshot, each with
   * its selected validity, by id. Forgotten, ended, harvested, child-profile and excluded memories are absent.
   */
  List<VisibleMemory> visible(String profileId, Collection<String> memoryIds, TemporalSnapshot s);

  /** The stored curation decisions of the profile, by subject id. */
  Map<String, Decision> decisions(String profileId);

  /** Inserts or replaces the decisions, one per subject. */
  void saveDecisions(String profileId, List<Decision> decisions);

  /** Deletes every decision of the profile whose subject is not in {@code subjectIds}. */
  void keepDecisions(String profileId, Set<String> subjectIds);
}
