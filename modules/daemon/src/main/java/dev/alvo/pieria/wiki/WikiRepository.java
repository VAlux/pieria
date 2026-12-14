package dev.alvo.pieria.wiki;

import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.SlotRole;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import static dev.alvo.pieria.wiki.WikiData.*;

/** Only available inside MemoryStore.readWiki/writeWiki; all methods are profile-scoped. */
public interface WikiRepository {
  boolean exists(String profile);
  State state(String profile);
  long watermark(String profile);
  TemporalSnapshot snapshot();
  List<Source> sources(String profile, TemporalSnapshot snapshot, String after, int limit);
  Optional<Source> source(String profile, String id, TemporalSnapshot snapshot);
  Instant nextBoundary(String profile, Instant now);
  List<Change> changes(String profile, long after, int limit);
  List<String> factPeers(String profile, String memoryId);
  List<String> candidateMemories(String profile, Source source, TemporalSnapshot snapshot, int limit);
  boolean distinctiveEntity(String profile, String entity, TemporalSnapshot snapshot);
  List<Page> pages(String profile, String after, int limit);
  /**
   * Active child pages of {@code parent}. With {@code generatedModel} set, only the pages whose current
   * article that model wrote and the directories with such a page somewhere below them.
   */
  List<Page> directory(String profile, String parent, String after, int limit, String generatedModel);
  int evidenceCount(String profile, String page, TemporalSnapshot snapshot);
  Optional<Page> page(String profile, String id);
  Optional<Page> anchor(String profile, String anchor);
  Page ensurePage(String profile, String kind, String title, String anchor, String parent);
  List<Member> members(String profile, String page);
  List<Member> evidenceMembers(String profile, String page, TemporalSnapshot snapshot, String after, int limit);
  List<Page> splitChildren(String profile, String parent);
  void replaceMembers(String profile, String page, List<String> memories);
  List<String> placements(String profile, String memory);
  void membership(String profile, String page, String memory, String role, double score);
  void removeMemberships(String profile, String memory);
  void refreshPage(String profile, String page, TemporalSnapshot snapshot);
  void syncClusters(String profile, TemporalSnapshot snapshot);
  List<ClusterClaim> clusterClaims(String profile, Page page, TemporalSnapshot snapshot, List<Evidence> selected);
  void checkpoint(String profile, State state);
  void checked(String profile, String page, long watermark, Instant boundary);
  List<Link> links(String profile, String page);
  void related(String profile, String page, String target);
  String canonical(String profile, String id);
  void merge(String profile, String from, String into);
  boolean confirmMerge(String profile, String left, String right, String signature, String round);
  boolean pendingMerges(String profile);
  void finishMergeRound(String profile, String round);
  List<String> searchPages(String profile, String match, int limit);
  List<Source> searchSources(String profile, String match, float[] embedding, TemporalSnapshot snapshot, int limit);
  Optional<Version> version(String profile, String id);
  Optional<Job> job(String profile, String id);
  Optional<Job> latestJob(String profile, String page);
  Optional<Job> liveJob(String profile, String page);
  /**
   * Queues {@code bundle}'s article, or returns the live job already writing it. {@code use} names the
   * member that must write it ({@code null} lets the slot choose); a live job for the same evidence
   * with another requested member is replaced.
   */
  Job enqueue(String profile, Bundle bundle, int queueLimit, SlotRole use);
  Optional<Job> claim(String profile, Instant now, int maxAttempts);
  boolean heartbeat(Job job, Instant now);
  void finish(Job job, String status, String code, Instant retryAt);
  /**
   * Stores {@code body} as the version {@code servedBy} wrote for the job's evidence and makes it the
   * page's current article. False when the inputs moved, the job lost its lease, or any version of
   * the same evidence was suppressed, whichever model wrote it.
   */
  boolean publish(Job job, Bundle current, String body, ServedBy servedBy);
  boolean forgotten(String profile, Bundle bundle);
}
