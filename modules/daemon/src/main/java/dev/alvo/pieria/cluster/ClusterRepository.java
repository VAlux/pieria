package dev.alvo.pieria.cluster;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.alvo.pieria.api.response.ConflictResponse;
import dev.alvo.pieria.api.response.DerivedSource;
import dev.alvo.pieria.api.response.GeneratedBy;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.SlotRole;
import java.util.List;
import java.util.Optional;
import java.util.Map;

/** Persistence seam for versioned knowledge containers. Mutations run inside MemoryStore.writeClusters. */
public interface ClusterRepository {
  record Member(String kind, String id) {
    public Member {
      if (!"memory".equals(kind) && !"cluster".equals(kind))
        throw new IllegalArgumentException("member kind must be memory or cluster");
      if (id == null || id.isBlank()) throw new IllegalArgumentException("member id is required");
    }
  }
  record Cluster(String id, String profileId, int revision, String title, String scope,
                 String state, int directCount, int distinctOriginalCount, String freshness) {}
  record Structure(int revision, String title, String scope, String state,
                   String recordedAt, String actor, String reason, List<Member> members) {}
  record Detail(Cluster cluster, List<Member> members, List<String> parents,
                List<Structure> history) {}
  record Source(String memoryId, String assertionRevisionId) {}
  /** {@code origin} is where an outside original came from; null for the person's own memory. */
  record Evidence(String memoryId, String assertionRevisionId, String content, String sessionId,
                  MemoryOrigin origin) {}
  record Claim(String text, List<Source> supports, List<Source> covers) {}
  /**
   * {@code conflicts} are the open conflicts on the cluster's originals now; absent when there are none.
   * {@code generatedBy} is the model that wrote the synthesis; null for one stored without provenance.
   * {@code derivedFrom} is every outside source it rests on; empty when it was built from own memories only.
   */
  record Synthesis(String id, String clusterId, int structureRevision, String body,
                   String fingerprint, String status, List<Claim> claims, GeneratedBy generatedBy,
                   List<DerivedSource> derivedFrom,
                   @JsonInclude(JsonInclude.Include.NON_NULL) List<ConflictResponse.Notice> conflicts) {
    public Synthesis withConflicts(List<ConflictResponse.Notice> notices) {
      return new Synthesis(id,clusterId,structureRevision,body,fingerprint,status,claims,generatedBy,derivedFrom,notices);
    }
  }
  record Run(String id, String profileId, String state, String trigger, String checkpoint,
             String createdAt, String updatedAt, TemporalSnapshot snapshot,
             long eventAfter, long eventThrough) {}
  /** {@code use} is the member the item must be written by; null lets the slot choose. */
  record Regeneration(String itemId, String clusterId, int expectedRevision, int attempts, SlotRole use) {}
  record Work(String id,String subjectKind,String subjectId,String stage,String status,
              int attempts,String output) {}
  record Topic(String key,String title,String scope,List<Member> members) {
    public Topic(String key,List<Member> members) {this(key,key,"topic-key:"+key,members);}
  }

  Cluster create(String profileId, String title, String scope, List<Member> members, String actor);
  Cluster edit(String profileId, String clusterId, int expectedRevision, String title, String scope,
               List<Member> members, String actor, String reason);
  Cluster dissolve(String profileId, String clusterId, int expectedRevision, String actor);
  Cluster restore(String profileId, String clusterId, int expectedRevision, int sourceRevision, String actor);
  Optional<Detail> detail(String profileId, String clusterId, TemporalSnapshot snapshot);
  /** Active clusters matching {@code query}; with {@code generatedModel} set, only those whose current synthesis that model wrote. */
  List<Cluster> list(String profileId, String query, int limit, TemporalSnapshot snapshot, String generatedModel);
  List<Member> descendants(String profileId, String clusterId, int offset, int limit, TemporalSnapshot snapshot);
  Optional<Synthesis> synthesis(String profileId, String clusterId, TemporalSnapshot snapshot);
  List<Evidence> evidence(String profileId, String clusterId, TemporalSnapshot snapshot);
  /**
   * The open disputes touching the cluster's evidence at the snapshot, with both sides eligible for synthesis. Each
   * notice names the touched originals.
   */
  List<Dispute.Notice> disputes(String profileId, String clusterId, TemporalSnapshot snapshot);
  String fingerprint(String profileId, String clusterId);
  Synthesis publish(String profileId, String clusterId, int expectedRevision, String fingerprint,
                    String body, List<Claim> claims, String modelVersion, String promptVersion,
                    String validation, String actor, List<float[]> claimEmbeddings, ServedBy servedBy);
  default Synthesis publish(String profileId, String clusterId, int expectedRevision, String fingerprint,
                    String body, List<Claim> claims, String modelVersion, String promptVersion,
                    String validation, String actor, ServedBy servedBy) {
    return publish(profileId,clusterId,expectedRevision,fingerprint,body,claims,modelVersion,
      promptVersion,validation,actor,List.of(),servedBy);
  }
  Run startRun(String profileId, String trigger);
  Optional<Run> run(String profileId, String runId);
  List<Run> runs(String profileId, int limit);
  List<Work> work(String profileId, String runId, int limit);
  List<Map<String,Object>> auditEvents(String profileId,String runId,int limit);
  Run transitionRun(String profileId, String runId, String action);
  Optional<Run> claimRun(String workerId);
  void renewRun(String runId, String workerId);
  boolean canPublishRun(String profileId, String runId, String workerId);
  List<Topic> topics(String profileId, String after, int limit, TemporalSnapshot snapshot);
  List<Topic> entityTopics(String profileId,String after,int limit,TemporalSnapshot snapshot);
  List<String> discoverySeeds(String profileId,String after,int limit,TemporalSnapshot snapshot,
                              long eventAfter,long eventThrough);
  List<Topic> broaderTopics(String profileId,String after,int limit);
  boolean protectedGroup(String profileId,List<Member> members);
  Optional<Cluster> overlappingDiscovery(String profileId,List<Member> members);
  void checkpoint(String runId, String topicKey, String status, String detail);
  void finishSlice(String runId, boolean exhausted);
  /** Queues a regeneration; {@code use} names the member that must write it, {@code null} lets the slot choose. */
  void enqueueRegeneration(String runId, String clusterId, long expectedRevision, SlotRole use);
  void enqueueDirtyRegenerations(String runId,String profileId);
  List<Regeneration> pendingRegenerations(String runId, int limit);
  void finishRegeneration(String itemId, String status, String detail);
  Optional<Cluster> byScope(String profileId, String scope);
  boolean excluded(String profileId, String clusterId, Member member);
  /**
   * A source's switch flipped, or the source was removed: dirties every active cluster resting on one of its
   * memories, and when {@code on} queues those memories for discovery again. Safe to repeat.
   */
  void sourceSwitched(String profileId, String sourceId, boolean on);
  /** The profile's switched-on outside sources, whose memories discovery may group. */
  java.util.Set<String> synthesisSources(String profileId);
  List<Run> activateDueBoundaries(java.time.Instant now);
  Map<String,Object> exportProfile(String profileId);
  void deleteProfile(String profileId);
}
