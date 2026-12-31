package dev.alvo.pieria.storage;

import dev.alvo.pieria.api.request.SourceChangeRequest;
import dev.alvo.pieria.api.response.SourceChangeResponse;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.api.request.RevisionRequest;
import dev.alvo.pieria.api.response.RevisionResponse;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.domain.ExportRow;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.freshness.FolderLink;
import dev.alvo.pieria.domain.graph.Edge;
import dev.alvo.pieria.domain.graph.Entity;
import dev.alvo.pieria.domain.graph.GraphCounts;
import dev.alvo.pieria.domain.graph.GraphFragment;
import dev.alvo.pieria.domain.graph.IncidentEdge;
import dev.alvo.pieria.domain.graph.NeighborHop;
import dev.alvo.pieria.domain.graph.RankedEntity;
import dev.alvo.pieria.domain.graph.RelationTotal;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentCounts;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.NowRow;
import dev.alvo.pieria.domain.memory.Derivation;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.memory.MemorySearchPage;
import dev.alvo.pieria.domain.memory.MemorySearchQuery;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.Message;
import dev.alvo.pieria.domain.memory.SessionActivity;
import dev.alvo.pieria.domain.memory.TopicKeyEntry;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.domain.profile.ProfileCount;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.profile.ProfileStats;
import dev.alvo.pieria.domain.profile.ProfileUsage;
import dev.alvo.pieria.domain.sleep.SleepRun;
import dev.alvo.pieria.domain.sleep.SleepStamp;
import dev.alvo.pieria.domain.temporal.ConflictDecision;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.ingestion.model.OutboxEntry;
import dev.alvo.pieria.model.usage.InferenceTier;
import dev.alvo.pieria.model.usage.UsageLine;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.tools.Tokens;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The single persistence seam behind all storage backends.
 * All ingestion writes and retrieval channels are defined against this interface.
 */
public interface MemoryStore {
  /** Snapshot-aware graph reads; model calls must stay outside the callback. */
  default <T> T readClusters(java.util.function.Function<dev.alvo.pieria.cluster.ClusterRepository,T> work) {
    throw new UnsupportedOperationException("Cluster storage unavailable");
  }

  /** Serialized SQLite graph edits and synthesis publication. */
  default <T> T writeClusters(java.util.function.Function<dev.alvo.pieria.cluster.ClusterRepository,T> work) {
    throw new UnsupportedOperationException("Cluster storage unavailable");
  }

  /** Generated cluster memory is usable only while all pinned source evidence is eligible. */
  default boolean eligibleClusterMemory(String profileId, String memoryId, TemporalSnapshot snapshot,
                                        boolean excludeCodeDerived) {
    return true;
  }

  default java.util.Set<String> clusterCoveredOriginals(String profileId, String memoryId,
      String query, TemporalSnapshot snapshot) {
    return java.util.Set.of();
  }
  /** Bounded lexical and semantic hits on validated claims, resolved to eligible syntheses. */
  default List<Memory> searchClusterClaims(String profileId,String query,TemporalSnapshot snapshot,
                                           boolean excludeCodeDerived,int limit) {
    return searchClusterClaims(profileId,query,null,snapshot,excludeCodeDerived,limit);
  }
  default List<Memory> searchClusterClaims(String profileId,String query,float[] queryEmbedding,
                                           TemporalSnapshot snapshot,boolean excludeCodeDerived,int limit) {
    return List.of();
  }
  default List<Memory> relevantClusterParents(String profileId,List<String> seedMemoryIds,String query,
                                              TemporalSnapshot snapshot,boolean excludeCodeDerived,int limit) {
    return List.of();
  }
  /** A short snapshot-consistent wiki read. The callback must not perform model/network I/O. */
  default <T> T readWiki(java.util.function.Function<dev.alvo.pieria.wiki.WikiRepository,T> work) {
    throw new UnsupportedOperationException("Wiki storage unavailable");
  }
  /** Atomic wiki mutation/publication. Never retain the repository or call a model in the callback. */
  default <T> T writeWiki(java.util.function.Function<dev.alvo.pieria.wiki.WikiRepository,T> work) {
    throw new UnsupportedOperationException("Wiki storage unavailable");
  }

  record FactHistory(String factGroup, List<RevisionResponse> revisions,
                     List<TemporalValidity> segments, List<TemporalValidity> selected) {}

  default List<RevisionResponse> conflictCandidates(String profileId, Memory incoming, GraphFragment graph, int limit) {
    return conflictCandidates(profileId, incoming, limit);
  }

  default List<RevisionResponse> conflictCandidates(String profileId, Memory incoming, int limit) {
    return List.of();
  }

  default List<TemporalValidity> validityHistory(String profileId, String memoryId) { return List.of(); }

  default boolean supportsTemporalHistory() { return false; }

  default TemporalSnapshot temporalSnapshot(String asOf, String knownAsOf) {
    return TemporalSnapshot.resolve(asOf, knownAsOf, Instant.now(), Long.MAX_VALUE);
  }

  default <T> T atSnapshot(TemporalSnapshot snapshot, Supplier<T> action) {
    return action.get();
  }

  /**
   * Runs {@code action} with retrieval queries limited to memories {@code filter} admits. Backends
   * that do not implement this rely on the recall service's own filter over the returned hits.
   */
  default <T> T atSourceFilter(SourceFilter filter, Supplier<T> action) {
    return action.get();
  }

  /**
   * What each derived memory among {@code memoryIds} was built from, in one read; ids that are not
   * derived are absent. Backends without provenance return none, so every memory is judged by its origin.
   */
  default Map<String, Derivation> derivations(Collection<String> memoryIds) {
    return Map.of();
  }

  /**
   * Runs {@code action} with recall reads for {@code scope}'s primary profile widened to the whole
   * scope. Backends without a profile hierarchy run {@code action} as is.
   */
  default <T> T atProfileScope(ProfileScope scope, Supplier<T> action) {
    return action.get();
  }

  default List<TemporalValidity> selectedValidity(String memoryId, TemporalSnapshot snapshot) {
    return List.of();
  }

  default List<RevisionResponse> revisions(String profileId, String memoryId) {
    return List.of();
  }

  default RevisionResponse revise(String profileId, String memoryId, RevisionRequest request) {
    throw new UnsupportedOperationException("revisions not supported");
  }

  /**
   * Relate {@code memoryId}'s current assertions to the revision {@code decision} targets, when both
   * memories are already stored: their fact groups merge into the target's, and a {@code correction}
   * also invalidates the target. Returns {@code false}, changing nothing, when the target revision is
   * no longer current, either memory is forgotten, the target is the memory itself, the two already
   * share a fact group, or a correction would leave the memory an empty validity interval.
   */
  default boolean applyConflict(String profileId, String memoryId, ConflictDecision decision) {
    throw new UnsupportedOperationException("applyConflict(...) not implemented");
  }

  default Optional<FactHistory> factHistory(String profileId, String memoryId,
                                            TemporalSnapshot snapshot) {
    return Optional.empty();
  }


  /**
   * Look up a profile by name, creating it if absent.
   */
  Profile getOrCreateProfile(String name);

  /**
   * Create a brand-new, empty profile with this name. Unlike {@link #getOrCreateProfile}, this is
   * <em>not</em> idempotent: if a profile with that name already exists it throws
   * {@link dev.alvo.pieria.domain.error.ConflictException} rather than returning the existing one.
   */
  default Profile createProfile(String name) {
    findProfile(name).ifPresent(existing -> {
      throw ConflictException.profileExists(name);
    });
    return getOrCreateProfile(name);
  }

  /**
   * Create a brand-new, empty profile under {@code parentId}, or at top level when it is
   * {@code null}. Throws {@link dev.alvo.pieria.domain.error.ConflictException} if the name is taken.
   */
  default Profile createProfile(String name, String parentId) {
    Profile created = createProfile(name);
    if (parentId == null) {
      return created;
    }
    setProfileParent(created.id(), parentId);
    return new Profile(created.id(), created.name(), created.createdAt(), parentId);
  }

  /**
   * Put the profile under {@code parentId}, or at top level when it is {@code null}.
   * Reject a cycle in the same operation that writes the new parent link.
   */
  default void setProfileParent(String profileId, String parentId) {
    throw new UnsupportedOperationException("setProfileParent(...) not implemented");
  }

  /**
   * The profile's id followed by the ids of every profile below it, at any depth. A profile without
   * children yields just its own id, which is what a store without a hierarchy returns.
   */
  default List<String> profileSubtree(String profileId) {
    return List.of(profileId);
  }

  /**
   * The name of the profile that owns each of the given memories. Ids that match no memory are
   * absent from the map.
   */
  default Map<String, String> memoryOwnerNames(Collection<String> memoryIds) {
    return Map.of();
  }

  /**
   * Permanently delete a profile and everything owned by it — memories, raw messages, the
   * entity-relation graph, the code index, per-profile config and usage counters, and any vector
   * index rows. Unlike memory {@code forget} (logical supersession), this is a hard, irreversible
   * physical delete. The profile's children are not deleted: they move up to its parent, or to top
   * level. No-op for a profile id that does not exist.
   */
  default void deleteProfile(String profileId) {
    throw new UnsupportedOperationException("deleteProfile(...) not implemented");
  }

  /** Physically removes a session's raw messages, which also takes them out of full-text search. */
  default void deleteSessionMessages(String profileId, String sessionId) {
    throw new UnsupportedOperationException("deleteSessionMessages(...) not implemented");
  }

  /** Ids of the session's memories that have not been forgotten, including ended ones. */
  default List<String> activeMemoryIdsInSession(String profileId, String sessionId) {
    throw new UnsupportedOperationException("activeMemoryIdsInSession(...) not implemented");
  }

  /** Forgets which of a session's chunks were extracted, so the next ingest processes them again. */
  default void clearChunkLedger(String profileId, String sessionId) {
    throw new UnsupportedOperationException("clearChunkLedger(...) not implemented");
  }

  /**
   * Find a profile by name, or {@code null} if it does not exist.
   */
  Optional<Profile> findProfile(String name);

  /**
   * All profiles with their active (non-superseded) memory counts, ordered by name.
   */
  default List<ProfileCount> listProfiles() {
    throw new UnsupportedOperationException("listProfiles() not implemented");
  }

  /**
   * Aggregate counts over a single profile's memories (active totals, by-type breakdown,
   * superseded count, distinct active sessions, and the active createdAt range).
   */
  default ProfileStats profileStats(String profileId) {
    throw new UnsupportedOperationException("profileStats(...) not implemented");
  }

  /**
   * Accumulate one recall into the profile's lifetime savings counters: bump {@code recall_count}
   * and add {@code max(0, sourceTokens − answerTokens)} — the cost avoided by not re-reading the
   * source material behind the evidence. Best-effort and accounting-only — a no-op for backends
   * that do not track usage.
   */
  default void recordRecallUsage(String profileId, long sourceTokens, long answerTokens) {
  }

  /**
   * Σ {@code source_tokens} over the active memories among {@code memoryIds} within this profile —
   * the raw source material behind a recall's evidence. Duplicate ids are counted once. Returns
   * {@code 0} for an empty id set or a backend that does not track provenance.
   */
  default long sumActiveSourceTokens(String profileId, Collection<String> memoryIds) {
    return 0L;
  }

  /**
   * Accumulate one ingest into the profile's lifetime savings counters: bump {@code ingest_count}
   * and add the raw-message and distilled-memory token totals. Best-effort and accounting-only — a
   * no-op for backends that do not track usage.
   */
  default void recordIngestUsage(String profileId, long ingestedTokens, long storedTokens) {
  }

  /**
   * The profile's lifetime savings counters, or {@link ProfileUsage#empty()} when the backend does
   * not track usage or the profile has no row yet.
   */
  default ProfileUsage usageStats(String profileId) {
    return ProfileUsage.empty();
  }

  /**
   * Accumulate one operation's real provider token usage into the profile's lifetime inference-spend
   * counters, per {@link InferenceTier} and serving member. {@code lines} come from an
   * {@code InferenceUsageAccumulator}; each line's cost is added as priced when it was recorded and
   * an empty list is a no-op. Best-effort and accounting-only — a no-op for backends that do not
   * track spend.
   */
  default void recordInferenceUsage(String profileId, List<UsageLine> lines) {
  }

  /**
   * The profile's lifetime inference-spend lines, one per tier and serving member, or an empty list
   * when the backend does not track spend or the profile has no rows yet.
   */
  default List<UsageLine> inferenceUsage(String profileId) {
    return List.of();
  }

  /**
   * Insert raw conversation messages with profile-scoped content-addressed ids (insert-or-ignore,
   * idempotent within one profile).
   */
  void insertMessages(String profileId, String sessionId, List<Message> messages);

  /**
   * Insert a single memory with a profile-scoped content-addressed id (insert-or-ignore). Returns
   * the stored memory with its assigned id and timestamp.
   */
  Memory insertMemory(String profileId, Memory memory);

  /**
   * Ingestion write, all in one transaction:
   * <ol>
   *   <li>For keyed types ({@code fact}/{@code instruction}) with a {@code topic_key}, find the
   *       active memory sharing {@code (profileId, type, topic_key)}; if present, mark it
   *       superseded and point the new row's {@code supersedes} at it, and delete its embedding.
   *       An {@code event} memory is keyed-supersedable too, but only under the
   *       {@code trace:outcome:} topic-key namespace — this is how a later run of a command
   *       replaces the recorded outcome of an earlier run of the same command. {@code task} is
   *       never supersedable, and an ordinary (non-trace) {@code event} stays append-only.</li>
   *   <li>Failing that, find an active {@code fact}/{@code instruction} whose content is a near
   *       duplicate of the incoming one and supersede that instead — the extractor invents a fresh
   *       {@code topic_key} per run, so the same fact restated next session would otherwise
   *       accumulate rather than supersede. This near-duplicate fallback never applies to
   *       {@code event}/{@code task}.</li>
   *   <li>Insert the new memory (insert-or-ignore on content-addressed id).</li>
   *   <li>Enqueue a vectorization outbox row unless the type is {@code task} (tasks are not embedded).</li>
   * </ol>
   * Returns the outcome describing the stored row and any superseded predecessor.
   */
  default StoreOutcome store(String profileId, Memory memory) {
    return store(profileId, memory, GraphFragment.empty());
  }

  /**
   * Ingestion write with an attached graph fragment, all in one transaction: the same memory
   * insert/supersession/outbox steps as {@link #store(String, Memory)}, plus persisting the
   * fragment's entities and edges (each edge tagged with the stored memory's id as provenance).
   * The graph extraction model call must happen <em>before</em> this method so no model I/O occurs
   * inside the transaction. An {@link GraphFragment#empty()} fragment makes this equivalent to the
   * two-arg form.
   *
   * <p>Source tokens default to the memory's own content: a memory written without ingest
   * provenance (the explicit {@code remember} path) was never distilled from anything larger, so
   * recalling it saves nothing.
   */
  default StoreOutcome store(String profileId, Memory memory, GraphFragment graph) {
    return store(profileId, memory, graph, Tokens.estimate(memory.content()));
  }

  /**
   * As {@link #store(String, Memory, GraphFragment)}, recording {@code sourceTokens} — the raw
   * source material this memory was distilled from — on the stored row. Ingest passes each
   * memory's proportional slice of its source chunk; the savings figure reported by
   * {@link #recordRecallUsage} is computed against these totals.
   */
  default StoreOutcome store(String profileId, Memory memory, GraphFragment graph, long sourceTokens) {
    throw new UnsupportedOperationException("store(...) not implemented");
  }

  /**
   * Active (non-superseded) memories sharing {@code (profileId, type, topicKey)}. Empty for null keys.
   */
  default List<Memory> findActiveByTopicKey(String profileId, MemoryType type, String topicKey) {
    throw new UnsupportedOperationException("findActiveByTopicKey(...) not implemented");
  }

  /**
   * Blocking step for near-duplicate detection: active user memories of {@code type} in
   * {@code profileId} whose content shares vocabulary with {@code content}, best FTS match first
   * and capped at {@code limit}. These are <em>candidates</em> — the caller scores them and decides
   * what counts as a duplicate. Comparing against every memory in the profile would not scale, and
   * a near-identical restatement always shares most of its content words, so the FTS ranking is a
   * sound filter.
   */
  default List<Memory> findNearDuplicateCandidates(
    String profileId, MemoryType type, String content, int limit) {
    throw new UnsupportedOperationException("findNearDuplicateCandidates(...) not implemented");
  }

  /**
   * Look up a single memory by id across the whole store (the outbox is profile-agnostic; the
   * vectorization worker needs {@code embed_text} by memory id).
   */
  default Optional<Memory> findMemoryById(String memoryId) {
    throw new UnsupportedOperationException("findMemoryById(...) not implemented");
  }

  /**
   * Drain up to {@code batchSize} pending outbox rows (oldest first) for the vectorization worker.
   */
  default List<OutboxEntry> drainOutbox(int batchSize) {
    throw new UnsupportedOperationException("drainOutbox(...) not implemented");
  }

  /**
   * Record a failed vectorization attempt: increment {@code attempts} and log {@code lastError}.
   */
  default void recordOutboxFailure(String memoryId, String lastError) {
    throw new UnsupportedOperationException("recordOutboxFailure(...) not implemented");
  }

  /**
   * Drop an outbox row without persisting an embedding (used to abandon a poison message that has
   * exhausted its retries, or an orphaned row whose memory is gone).
   */
  default void deleteOutboxRow(String memoryId) {
    throw new UnsupportedOperationException("deleteOutboxRow(...) not implemented");
  }

  /**
   * Persist an embedding for a memory and delete its outbox row, in one transaction (the outbox
   * row is removed only after the embedding write commits).  stores the raw vector on the
   * memory row;  builds the {@code sqlite-vec} index from it.
   */
  default void completeVectorization(String memoryId, float[] embedding) {
    throw new UnsupportedOperationException("completeVectorization(...) not implemented");
  }

  /**
   * Current vectorization-outbox depth when the backend can report it. Used only for local status;
   * backends that do not expose an outbox can leave this empty.
   */
  default OptionalLong vectorizationOutboxDepth() {
    return OptionalLong.empty();
  }

  /**
   * Whether embedded vector search is available: the native {@code sqlite-vec} extension loaded
   * AND {@code pieria.retrieval.vector-enabled} is true. When false, the vector channels are
   * no-ops and {@link #vectorSearch} returns an empty list so recall degrades to FTS + keyed.
   */
  default boolean isVectorSearchAvailable() {
    return false;
  }

  // ---- sqlite-vec index + FTS5 retrieval channels ----

  /**
   * Upsert an embedding into the {@code memories_vec} index for {@code memoryId}. No-op when vector
   * search is unavailable. Tasks must never be passed here (they are excluded from the index).
   */
  default void upsertEmbedding(String memoryId, float[] embedding) {
    throw new UnsupportedOperationException("upsertEmbedding(...) not implemented");
  }

  /**
   * Delete the {@code memories_vec} row for {@code memoryId} (used on supersession/forget). No-op
   * when vector search is unavailable.
   */
  default void deleteEmbedding(String memoryId) {
    throw new UnsupportedOperationException("deleteEmbedding(...) not implemented");
  }

  /**
   * Memory FTS channel: FTS5 MATCH over {@code memories_fts}, joined to {@code memories},
   * filtered to {@code profileId} and the selected temporal snapshot, ordered by FTS rank
   * (best first). The query is sanitized so arbitrary user text cannot raise an FTS5 syntax error.
   */
  default List<Memory> searchMemoriesFts(String profileId, String matchQuery, int limit) {
    throw new UnsupportedOperationException("searchMemoriesFts(...) not implemented");
  }

  /**
   * Raw-message FTS safety net: FTS5 MATCH over {@code messages_fts} for {@code profileId};
   * returns ACTIVE memories whose {@code session_id} is among the matched messages' sessions, ranked
   * by message relevance then recency.
   */
  default List<Memory> searchMemoriesByMessageFts(String profileId, String matchQuery, int limit) {
    throw new UnsupportedOperationException("searchMemoriesByMessageFts(...) not implemented");
  }

  /** Verbatim recall evidence from raw harvest sources, which have no extracted memories. */
  default List<Memory> searchRawHarvestMessages(String profileId, String matchQuery, int limit) {
    return List.of();
  }

  /**
   * Exact topic-key channel: active {@code fact}/{@code instruction} memories whose
   * {@code topic_key} is in {@code topicKeys}, ordered by the position of the key in the input list
   * (priority) then {@code created_at} desc.
   */
  default List<Memory> exactKeyLookup(String profileId, List<String> topicKeys, int limit) {
    throw new UnsupportedOperationException("exactKeyLookup(...) not implemented");
  }

  /**
   * Direct/HyDE vector channel: exact distance ranking over stored embedding blobs, filtered
   * to the profile and temporal snapshot before LIMIT, excluding tasks and forgotten content. Returns an empty list when vector search is unavailable.
   */
  default List<Memory> vectorSearch(String profileId, float[] queryEmbedding, int limit) {
    throw new UnsupportedOperationException("vectorSearch(...) not implemented");
  }

  /**
   * The stored embeddings for {@code memoryIds} within {@code profileId}, keyed by memory id.
   *
   * <p>Reads the {@code embedding} BLOB column directly rather than the {@code memories_vec} index,
   * so it works whether or not vector search is available. Ids with no embedding — never vectorized,
   * still queued in the outbox, or {@code task} type, which is excluded from the index by design —
   * are simply absent from the result rather than mapped to null. Callers must therefore treat a
   * missing id as "cannot compare", not as "not similar".
   */
  default Map<String, float[]> embeddingsFor(String profileId, Collection<String> memoryIds) {
    return Map.of();
  }

  /**
   * Backfill {@code memories_vec} from retained {@code embedding} BLOBs for non-forgotten, vector-eligible
   * memories ({@code type != 'task'}) that are missing from the index.
   * Returns the count backfilled. No-op (returns 0) when vector search is unavailable.
   */
  default int backfillVectors() {
    return 0;
  }

  /**
   * Upsert the per-profile config overrides as canonical JSON (one row per profile, replaced
   * wholesale on each push from the CLI).
   */
  default void putProfileConfig(String profileId, String configJson) {
    throw new UnsupportedOperationException("putProfileConfig(...) not implemented");
  }

  /**
   * The stored per-profile config overrides JSON, or empty when the profile has none.
   */
  default Optional<String> getProfileConfig(String profileId) {
    throw new UnsupportedOperationException("getProfileConfig(...) not implemented");
  }

  /**
   * Remove the per-profile config overrides (the profile falls back to the global config).
   */
  default void clearProfileConfig(String profileId) {
    throw new UnsupportedOperationException("clearProfileConfig(...) not implemented");
  }

  /**
   * The incremental-onboarding ledger for one {@code (profile, scope)}: content hashes keyed by
   * document provenance. A document whose current hash matches its ledger entry was fully
   * processed by a previous onboard and can skip the model pipeline entirely. Empty when nothing
   * was onboarded yet.
   */
  default Map<String, String> ingestLedger(String profileId, String scope) {
    throw new UnsupportedOperationException("ingestLedger(...) not implemented");
  }

  /**
   * Upsert ledger entries for documents whose memories are now durably stored ({@code hashesByKey}:
   * content hash by document provenance). Callers write per completed batch — never ahead of the
   * store — so the ledger only ever claims work that actually finished.
   */
  default void recordIngestLedger(String profileId, String scope, Map<String, String> hashesByKey) {
    throw new UnsupportedOperationException("recordIngestLedger(...) not implemented");
  }

  /**
   * List active (non-superseded) memories, optionally filtered by type and/or session.
   * Null filters mean "no filter on that dimension". Convenience overload of
   * {@link #listMemories(String, MemoryType, String, boolean)} with {@code includeSuperseded=false}.
   */
  default List<Memory> listMemories(String profileId, MemoryType typeFilter, String sessionFilter) {
    return listMemories(profileId, typeFilter, sessionFilter, false);
  }

  /**
   * List memories, optionally filtered by type and/or session. Null filters mean "no filter on
   * that dimension". When {@code includeSuperseded} is false, only active (non-superseded)
   * memories are returned; when true, superseded memories are included as well. Ordered newest
   * first ({@code created_at} desc).
   */
  List<Memory> listMemories(String profileId, MemoryType typeFilter, String sessionFilter, boolean includeSuperseded);

  /**
   * One cursor-paged page of the console's memory list: text search over content, topic key and
   * session id, optional collapsing of trace outcomes per session, and per-type counts.
   */
  default MemorySearchPage searchMemories(
    String profileId, MemorySearchQuery query) {
    throw new UnsupportedOperationException("searchMemories(...) not implemented");
  }

  /** One memory of this profile, superseded ones included; empty when unknown or forgotten. */
  default Optional<Memory> findMemory(String profileId, String memoryId) {
    throw new UnsupportedOperationException("findMemory(...) not implemented");
  }

  /** Sessions seen through memories or raw messages, most recent first, optionally by id prefix. */
  default List<SessionActivity> listSessions(String profileId, String prefix, int limit) {
    throw new UnsupportedOperationException("listSessions(...) not implemented");
  }

  /**
   * The visible memory for each (type, topic key) whose key contains {@code text}, prefix matches
   * first. System namespaces ({@code code:}, {@code trace:}) are left out unless asked for.
   */
  default List<TopicKeyEntry> searchTopicKeys(String profileId, String text, MemoryType type,
                                              boolean includeSystem, int limit) {
    throw new UnsupportedOperationException("searchTopicKeys(...) not implemented");
  }

  /**
   * Mark a memory forgotten independently of temporal state; remove embeddings and queued work.
   * Returns {@code true} if a matching non-forgotten memory was found and updated.
   */
  boolean forgetMemory(String profileId, String memoryId);

  /** Tells {@code listener} about every later forget and profile deletion, for state kept outside the store. */
  default void onRemoval(RemovalListener listener) {
  }

  /** Called inside the removing transaction, so it must be quick, must not use the store and must tolerate a rollback. */
  interface RemovalListener {
    void memoryForgotten(String memoryId);

    void profileDeleted(String profileId);
  }

  /**
   * Export all memories for a profile as NDJSON-friendly rows.
   */
  List<ExportRow> exportProfile(String profileId);

  /**
   * Retrieval: keyed + lexical (LIKE) lookup over active memories and message text.
   * Shaped so additional channels can be added without changing callers.
   */
  List<RecallCandidate> findRecallCandidates(String profileId, String query, int limit);

  /**
   * Upsert a graph entity (insert-or-ignore on its content-addressed id). The id and createdAt are
   * computed when null. Returns the stored entity with its assigned id/timestamp.
   */
  default Entity upsertEntity(String profileId, Entity entity) {
    throw new UnsupportedOperationException("upsertEntity(...) not implemented");
  }

  /**
   * Upsert a graph edge (insert-or-ignore on its content-addressed id). The id and createdAt are
   * computed when null. Returns the stored edge with its assigned id/timestamp.
   */
  default Edge upsertEdge(String profileId, Edge edge) {
    throw new UnsupportedOperationException("upsertEdge(...) not implemented");
  }

  /**
   * Seed entities by normalized name: entities in {@code profileId} whose {@code name} is in
   * {@code names}, capped at {@code limit}. Used to seed the graph channel from query entities.
   */
  default List<Entity> findEntitiesByName(String profileId, List<String> names, int limit) {
    throw new UnsupportedOperationException("findEntitiesByName(...) not implemented");
  }

  /**
   * Entities appearing on edges whose {@code memory_id} is in {@code memoryIds} and whose source
   * memory is active. Used to seed the graph channel from wave-1 candidate memories.
   */
  default List<Entity> entitiesForMemories(String profileId, List<String> memoryIds, int limit) {
    throw new UnsupportedOperationException("entitiesForMemories(...) not implemented");
  }

  /**
   * Expand the active-edge neighborhood of {@code seedEntityIds} up to {@code depth} hops, bounded
   * by {@code fanout} newly-discovered entities per hop. Returns the reachable entity ids in BFS
   * order (seeds first), deduped. Only edges off active (non-superseded) memories are traversed.
   */
  default List<String> neighborhood(String profileId, List<String> seedEntityIds, int depth, int fanout) {
    throw new UnsupportedOperationException("neighborhood(...) not implemented");
  }

  /**
   * Active memories reachable from {@code entityIds} via provenance edges (an edge touches an
   * entity as source or target), ranked by proximity (earliest-listed touching entity wins) then
   * recency, deduped, capped at {@code limit}. Superseded memories never surface.
   */
  default List<Memory> findMemoriesByEntities(String profileId, List<String> entityIds, int limit) {
    throw new UnsupportedOperationException("findMemoriesByEntities(...) not implemented");
  }

  /**
   * Active code-derived memories whose {@code payload.symbolIds} array intersects {@code symbolIds}.
   * This is the provenance link the Phase 13 code channels use to resolve a symbol/edge hit back to
   * the {@code Memory} retrieval unit. Ordered most-recent first, deduped, capped at {@code limit}.
   */
  default List<Memory> findCodeMemoriesBySymbolIds(String profileId, List<String> symbolIds, int limit) {
    throw new UnsupportedOperationException("findCodeMemoriesBySymbolIds(...) not implemented");
  }

  /**
   * Profile-wide graph totals for the explorer's status line: connected entities and active edges.
   *
   * <p>Every read below shares one definition of "active": the edge's provenance memory is not
   * superseded. Entities reachable only through superseded edges are invisible to all of them.
   */
  default GraphCounts graphCounts(String profileId) {
    throw new UnsupportedOperationException("graphCounts(...) not implemented");
  }

  /**
   * Entity counts per normalized type across the whole profile, highest count first. Drives the
   * explorer's type facet, counting only entities supported by temporally visible evidence.
   */
  default Map<String, Integer> entityTypeCounts(String profileId) {
    throw new UnsupportedOperationException("entityTypeCounts(...) not implemented");
  }

  /**
   * The profile's hubs: entities with the highest active-edge degree, capped at {@code limit}.
   * When {@code types} is non-empty only entities of those types are considered. This is the
   * explorer's landing set — the whole graph is never returned.
   */
  default List<RankedEntity> topEntitiesByDegree(String profileId, List<String> types, int limit) {
    throw new UnsupportedOperationException("topEntitiesByDegree(...) not implemented");
  }

  /**
   * Entity name search for the explorer's search box: case-insensitive substring match over
   * normalized names, ranked by degree, optionally narrowed to {@code types}, capped at
   * {@code limit}. Unlike {@link #findEntitiesByName} (exact names, retrieval seeding) this is a
   * human-facing lookup.
   */
  default List<RankedEntity> searchEntities(String profileId, String query, List<String> types, int limit) {
    throw new UnsupportedOperationException("searchEntities(...) not implemented");
  }

  /**
   * Bounded breadth-first walk out from {@code seedEntityId} over active edges, up to {@code depth}
   * hops and at most {@code fanout} newly-discovered entities per hop, optionally restricted to
   * {@code types}. Returns the seed (hop {@code 0}) followed by everything reached, in BFS order.
   *
   * <p>Distinct from {@link #neighborhood} — that one seeds from many entities and returns bare ids
   * for the retrieval graph channel; this one carries hop distance and a type filter for the viewer.
   */
  default List<NeighborHop> graphNeighborhood(String profileId, String seedEntityId, int depth,
                                              List<String> types, int fanout) {
    throw new UnsupportedOperationException("graphNeighborhood(...) not implemented");
  }

  /**
   * Active edges with <em>both</em> endpoints inside {@code entityIds} — the edges the viewer can
   * actually draw once its node set is fixed. Edges leaving the set are omitted rather than drawn
   * as dangling stubs.
   */
  default List<Edge> inducedEdges(String profileId, List<String> entityIds) {
    throw new UnsupportedOperationException("inducedEdges(...) not implemented");
  }

  /**
   * Hydrate entities by id, profile-scoped. Ids not present in the profile are silently skipped.
   */
  default List<Entity> findEntitiesByIds(String profileId, List<String> entityIds) {
    throw new UnsupportedOperationException("findEntitiesByIds(...) not implemented");
  }

  /**
   * Active-edge degree per entity id. Ids with no active edge are absent from the map rather than
   * mapped to zero.
   */
  default Map<String, Integer> entityDegrees(String profileId, List<String> entityIds) {
    throw new UnsupportedOperationException("entityDegrees(...) not implemented");
  }

  /**
   * Every active edge touching {@code entityId}, in either direction, with the entity at the far end
   * resolved, newest first, capped at {@code limit}. Backs the inspector's relation list.
   */
  default List<IncidentEdge> incidentEdges(String profileId, String entityId, int limit) {
    throw new UnsupportedOperationException("incidentEdges(...) not implemented");
  }

  /**
   * For each cluster, the entities (id → name) that active edges attach to its current transitive
   * member memories. Clusters with no such entity are absent.
   */
  default Map<String, Map<String, String>> clusterEntities(String profileId, Collection<String> clusterIds) {
    throw new UnsupportedOperationException("clusterEntities(...) not implemented");
  }

  /** Active edges touching {@code entityId} counted per relation and direction, largest first. */
  default List<RelationTotal> relationTotals(String profileId, String entityId) {
    throw new UnsupportedOperationException("relationTotals(...) not implemented");
  }

  /**
   * Active, non-{@code TASK} memories that carry no graph edges and have not yet been through orphan
   * adoption ({@code graph_adopted_at IS NULL}), oldest first, capped at {@code limit}. These are the
   * "orphans" that graph adoption (onboarding, harvest and sleep) retroactively weaves into the graph (typically {@code remember}-
   * authored memories, which are stored with an empty fragment). See
   * {@link dev.alvo.pieria.graph.GraphAdoptionService}.
   */
  default List<Memory> findGraphOrphans(String profileId, int limit) {
    throw new UnsupportedOperationException("findGraphOrphans(...) not implemented");
  }

  /**
   * Count of the same set {@link #findGraphOrphans} returns, for a cheap dry-run and a stable
   * progress total.
   */
  default long countGraphOrphans(String profileId) {
    throw new UnsupportedOperationException("countGraphOrphans(...) not implemented");
  }

  /**
   * The subset of {@code memoryIds} that are graph orphans under the same predicate
   * {@link #findGraphOrphans} uses: active, not {@code TASK}, {@code graph_adopted_at IS NULL} and no
   * edges. Unknown ids and ids of other profiles are simply absent from the result.
   */
  default Set<String> graphOrphanIds(String profileId, Collection<String> memoryIds) {
    throw new UnsupportedOperationException("graphOrphanIds(...) not implemented");
  }

  /**
   * Session-scoped orphan page used by automatic onboarding enrichment.
   */
  default List<Memory> findGraphOrphans(String profileId, List<String> sessionIds, int limit) {
    throw new UnsupportedOperationException("findGraphOrphans(..., sessions, ...) not implemented");
  }

  /**
   * Count of session-scoped orphans used by automatic onboarding enrichment.
   */
  default long countGraphOrphans(String profileId, List<String> sessionIds) {
    throw new UnsupportedOperationException("countGraphOrphans(..., sessions) not implemented");
  }

  /**
   * Retroactively attach an already-extracted fragment to an existing memory, then stamp
   * {@code graph_adopted_at} so a genuinely-edgeless memory is never re-extracted. No re-store of the
   * memory occurs (so no {@code topic_key} supersession is re-triggered and no vectorization is
   * re-enqueued). Idempotent: entity/edge upserts are insert-or-ignore, and an empty fragment only
   * stamps the marker. Runs in one transaction.
   */
  default void attachGraph(String profileId, String memoryId, GraphFragment graph) {
    throw new UnsupportedOperationException("attachGraph(...) not implemented");
  }

  /**
   * Stamp {@code graph_adopted_at} without attaching a fragment — "this memory's graph is already
   * settled; never send it through orphan adoption". Used by the code indexer, which derives its
   * memories' graph deterministically from the parse and so must never pay for a model call over
   * machine-generated template text. Idempotent.
   */
  default void markGraphAdopted(String profileId, String memoryId) {
    throw new UnsupportedOperationException("markGraphAdopted(...) not implemented");
  }

  /**
   * Whether {@code memoryId} has been through graph adoption ({@code graph_adopted_at IS NOT NULL}).
   * Lets the code indexer detect derived memories stored before deterministic projection existed and
   * repair them on the next index pass. {@code false} when the memory does not exist.
   */
  default boolean isGraphAdopted(String profileId, String memoryId) {
    throw new UnsupportedOperationException("isGraphAdopted(...) not implemented");
  }

  /**
   * Memories of exactly {@code profileId} (never its sub-profiles) that have not slept: not forgotten,
   * {@code slept_at IS NULL}, newest first. Empty when {@code limit <= 0}.
   */
  default List<Memory> findUnslept(String profileId, int limit) {
    throw new UnsupportedOperationException("findUnslept(...) not implemented");
  }

  /**
   * How many memories of exactly {@code profileId} have not slept. {@code modelWorkOnly} leaves out
   * {@code task} memories and code-derived ones ({@code topic_key LIKE 'code:%'}), which sleep never
   * spends a model call on.
   */
  default long countUnslept(String profileId, boolean modelWorkOnly) {
    throw new UnsupportedOperationException("countUnslept(...) not implemented");
  }

  /**
   * Stamp {@code memoryIds} as slept at {@code sleptAt} by run {@code runId}. Only rows that are not
   * forgotten and have never slept are touched; returns how many were stamped.
   */
  default int stampSlept(String profileId, Collection<String> memoryIds, Instant sleptAt, String runId) {
    throw new UnsupportedOperationException("stampSlept(...) not implemented");
  }

  /** The sleep stamps of those of {@code memoryIds} that have slept; memories that have not are absent. */
  default Map<String, SleepStamp> sleepStamps(String profileId, Collection<String> memoryIds) {
    throw new UnsupportedOperationException("sleepStamps(...) not implemented");
  }

  /** Record the start of a sleep run. */
  default void insertSleepRun(SleepRun run) {
    throw new UnsupportedOperationException("insertSleepRun(...) not implemented");
  }

  /** Close a sleep run with its final state and outcome. */
  default void finishSleepRun(String runId, String state, Instant finishedAt, int memoriesSlept,
                              boolean wokeEarly, String result, String error) {
    throw new UnsupportedOperationException("finishSleepRun(...) not implemented");
  }

  /** The most recent sleep runs of a profile, newest {@code started_at} first. */
  default List<SleepRun> sleepRuns(String profileId, int limit) {
    throw new UnsupportedOperationException("sleepRuns(...) not implemented");
  }

  /** Start of the latest run that succeeded without being woken early, if any. */
  default Optional<Instant> lastCompletedSleep(String profileId) {
    throw new UnsupportedOperationException("lastCompletedSleep(...) not implemented");
  }

  /** Mark every run still {@code running} as {@code interrupted} (the daemon restarted); returns how many. */
  default int interruptRunningSleepRuns(Instant at) {
    throw new UnsupportedOperationException("interruptRunningSleepRuns(...) not implemented");
  }

  /** The memories waiting for an importance assessment, oldest first. Nothing is removed. */
  default List<AssessmentQueueEntry> drainAssessmentQueue(int limit) {
    throw new UnsupportedOperationException("drainAssessmentQueue(...) not implemented");
  }

  /** Save an assessment, replacing any earlier one, and take the memory off the queue. */
  default void saveAssessment(Assessment assessment) {
    throw new UnsupportedOperationException("saveAssessment(...) not implemented");
  }

  /** Count one more failed attempt to assess a queued memory. */
  default void recordAssessmentFailure(String memoryId) {
    throw new UnsupportedOperationException("recordAssessmentFailure(...) not implemented");
  }

  /** Take a memory off the assessment queue without assessing it. */
  default void dropAssessmentQueueRow(String memoryId) {
    throw new UnsupportedOperationException("dropAssessmentQueueRow(...) not implemented");
  }

  /**
   * Queue every memory that is not forgotten and has neither an assessment nor a queue row, the ones
   * visible now first; returns how many were queued.
   */
  default int backfillAssessmentQueue(Instant at) {
    throw new UnsupportedOperationException("backfillAssessmentQueue(...) not implemented");
  }

  /**
   * Queue every non-forgotten memory of {@code profileIds}, assessed or not, as bulk work stamped with
   * {@code use} (null: the slot chooses); returns how many rows were added or changed. A row already
   * queued as bulk work takes the new stamp and starts its attempts again; a row queued ahead of bulk
   * work is left as it is.
   */
  default int requeueAssessments(Collection<String> profileIds, Instant at, SlotRole use) {
    throw new UnsupportedOperationException("requeueAssessments(...) not implemented");
  }

  /** Take memories of {@code profileIds} that already have an assessment off the queue; returns how many. */
  default int unqueueAssessed(Collection<String> profileIds) {
    throw new UnsupportedOperationException("unqueueAssessed(...) not implemented");
  }

  /** Assessment progress over {@code profileIds}. */
  default AssessmentCounts assessmentCounts(Collection<String> profileIds) {
    throw new UnsupportedOperationException("assessmentCounts(...) not implemented");
  }

  /** The person's corrections to a memory, if any. */
  default Optional<Attention> findAttention(String memoryId) {
    throw new UnsupportedOperationException("findAttention(...) not implemented");
  }

  /**
   * Save the person's corrections to a memory. A row that overrides nothing, is not pinned and is not
   * dismissed is deleted instead. Nothing is written for a memory that does not exist or is
   * forgotten.
   *
   * @return whether the correction was saved: false when the memory is gone or forgotten
   */
  default boolean saveAttention(Attention attention) {
    throw new UnsupportedOperationException("saveAttention(...) not implemented");
  }

  /** The assessments of those of {@code memoryIds} that have one. */
  default Map<String, Assessment> assessments(Collection<String> memoryIds) {
    throw new UnsupportedOperationException("assessments(...) not implemented");
  }

  /** The corrections of those of {@code memoryIds} that have any. */
  default Map<String, Attention> attentions(Collection<String> memoryIds) {
    throw new UnsupportedOperationException("attentions(...) not implemented");
  }

  /** The ancestors of a profile, parent first up to the root; the profile itself is not included. */
  default List<String> profileAncestors(String profileId) {
    throw new UnsupportedOperationException("profileAncestors(...) not implemented");
  }

  /**
   * The non-cluster memories of {@code profileId} (and its sub-profiles when a profile scope is
   * bound) that are visible at the snapshot or not yet started, with their assessments and
   * corrections.
   */
  default List<NowRow> nowRows(String profileId, TemporalSnapshot snapshot) {
    throw new UnsupportedOperationException("nowRows(...) not implemented");
  }

  /**
   * Records that two current assertion revisions of {@code profileId} disagree. A pair already recorded, in either
   * order, is returned as it is, with its original reason.
   *
   * @throws IllegalArgumentException when the pair is one revision, one memory, or includes a generated synthesis
   * @throws dev.alvo.pieria.domain.error.NotFoundException when either revision is not currently visible
   */
  default Dispute.Opened openDispute(String profileId, String leftRevisionId, String rightRevisionId, String reason) {
    throw new UnsupportedOperationException("openDispute(...) not implemented");
  }

  /**
   * Closes an open dispute with {@code explanation}, keeping both assertions as they are.
   *
   * @throws dev.alvo.pieria.domain.error.ConflictException when {@code expectedVersionId} is not the current version, a
   *     side is no longer current, or the dispute is already explained
   */
  default Dispute explainDispute(String profileId, String id, String expectedVersionId, String explanation) {
    throw new UnsupportedOperationException("explainDispute(...) not implemented");
  }

  /** Opens an explained dispute again for a new {@code reason}; fails as {@link #explainDispute} does. */
  default Dispute reopenDispute(String profileId, String id, String expectedVersionId, String reason) {
    throw new UnsupportedOperationException("reopenDispute(...) not implemented");
  }

  /**
   * The profile's own disputes whose two sides are visible at {@code snapshot} and pass the bound source filter, newest
   * first. {@code memoryId} limits them to one memory, {@code before} continues a page.
   */
  default Dispute.Page disputes(String profileId, Dispute.State state, String memoryId, Long before, int limit,
                                TemporalSnapshot snapshot) {
    return new Dispute.Page(List.of(), null);
  }

  /** One dispute with its versions up to the snapshot, under the same rule as {@link #disputes}. */
  default Optional<Dispute.History> dispute(String profileId, String id, TemporalSnapshot snapshot) {
    return Optional.empty();
  }

  /**
   * The open disputes touching {@code memoryIds} at {@code snapshot}, whatever profile each memory lives in, with both
   * sides passing the bound source filter. A cluster memory is touched through the originals its claims rest on.
   */
  default List<Dispute.Notice> openDisputes(Collection<String> memoryIds, TemporalSnapshot snapshot) {
    return List.of();
  }

  /**
   * Records that a current assertion revision of a memory rests on {@code target}, accepting what the target holds now.
   * The same link made again is returned as it is.
   *
   * @throws IllegalArgumentException when the memory is a generated synthesis or would depend on itself
   * @throws dev.alvo.pieria.domain.error.NotFoundException when the memory or the target does not exist in the profile
   * @throws dev.alvo.pieria.domain.error.ConflictException when the revision no longer holds, or the target has no
   *     content to accept
   */
  default Dependency.Attached attachDependency(String profileId, String memoryId, String revisionId, Dependency.Target target) {
    throw new UnsupportedOperationException("attachDependency(...) not implemented");
  }

  /**
   * Accepts what the target holds now, points the link at {@code replacement} (only for a relink) or ends it. The memory
   * itself never changes. Empty after a detach.
   *
   * @throws dev.alvo.pieria.domain.error.ConflictException when the link or the target is not as the caller was shown it
   */
  default Optional<Dependency> reviewDependency(String profileId, String id, Dependency.Action action, String expectedVersionId,
                                                String expectedObservationId, Dependency.Target replacement) {
    throw new UnsupportedOperationException("reviewDependency(...) not implemented");
  }

  /**
   * The profile's own trace remedies for a command that hold at {@code snapshot} and pass the bound source filter, by id.
   * A remedy is a recipe that states when it applies.
   */
  default List<Memory> remedies(String profileId, String commandSignature, TemporalSnapshot snapshot) {
    return List.of();
  }

  /**
   * Whether {@code failed} and {@code succeeded} are still outcomes of that command with those results: neither forgotten
   * nor corrected, and both known at {@code snapshot}. An outcome that a later run replaced still counts, as history.
   */
  default boolean supportsRemedy(String profileId, String commandSignature, String failed, String succeeded, TemporalSnapshot snapshot) {
    return false;
  }

  /** A memory a person tied to a place in the code. {@code depth} is {@link #FILE}, or how deep the nearest folder is. */
  record PathMatch(String memoryId, int depth) {
    public static final int FILE = Integer.MAX_VALUE;
  }

  /**
   * The profile's own memories tied to any of {@code paths}, or to a folder that holds one, nearest place first and each
   * once. Reads only indexed rows: no model and no file.
   *
   * @throws IllegalArgumentException when {@code repository} is null and the matches lie in several checkouts
   */
  default List<PathMatch> memoriesAtPaths(String profileId, String repository, Collection<String> paths, TemporalSnapshot snapshot, int limit) {
    return List.of();
  }

  /** The folders {@code memoryId} is tied to at {@code snapshot}. */
  default List<FolderLink> folderLinks(String profileId, String memoryId, TemporalSnapshot snapshot) {
    return List.of();
  }

  /** Ties a revision that holds now to a folder with indexed files. {@code repository} null means the only checkout with it. */
  default FolderLink.Attached attachFolder(String profileId, String memoryId, String revisionId, String repository, String path) {
    throw new UnsupportedOperationException("attachFolder(...) not implemented");
  }

  default void detachFolder(String profileId, String id) {
    throw new UnsupportedOperationException("detachFolder(...) not implemented");
  }

  /** The profile's own dependencies whose claim and target are both readable at {@code snapshot}, oldest first. */
  default List<Dependency> dependencies(String profileId, TemporalSnapshot snapshot) {
    return List.of();
  }

  /** As {@link #dependencies(String, TemporalSnapshot)}, for {@code memoryIds} whatever profile each lives in. */
  default List<Dependency> dependenciesOf(Collection<String> memoryIds, TemporalSnapshot snapshot) {
    return List.of();
  }

  /** Things in the profile a memory could depend on, by name; up to {@code limit} of each kind. */
  default List<Dependency.Target> dependencyTargets(String profileId, String text, int limit) {
    return List.of();
  }

  /** What the memory's own provenance and text point at. */
  default List<Dependency.Target> suggestedDependencyTargets(String profileId, String memoryId, int limit) {
    return List.of();
  }

  /** A memory whose text may name code. {@code position} orders pages, newest first. */
  record DependencyCandidate(String memoryId, String revisionId, String content, long position) {
  }

  /** The code that can be linked now; a symbol is labelled with its qualified name, without a parameter count. */
  record DependencyIndex(List<Dependency.Target> files, List<Dependency.Target> symbols) {
  }

  /** The person's own current facts, instructions and events before {@code before}. */
  default List<DependencyCandidate> dependencyCandidates(String profileId, long before, int limit) {
    return List.of();
  }

  default DependencyIndex dependencyIndex(String profileId) {
    return new DependencyIndex(List.of(), List.of());
  }

  /** {@code targets} as suggestions for {@code memory}, without those a person linked, detached or dismissed before. */
  default List<Dependency.Suggestion> undecidedDependencies(String profileId, DependencyCandidate memory, List<Dependency.Target> targets) {
    return List.of();
  }

  /** Links each request on its own, in order, so one that is stale does not stop the others. */
  default List<Dependency.Outcome> attachDependencies(String profileId, List<Dependency.Request> requests) {
    throw new UnsupportedOperationException("attachDependencies(...) not implemented");
  }

  /** Stops suggesting each request's target for its memory, until the memory is corrected. */
  default void dismissDependencies(String profileId, List<Dependency.Request> requests) {
    throw new UnsupportedOperationException("dismissDependencies(...) not implemented");
  }

  /**
   * Outcome of {@link #store(String, Memory)}: the stored memory, the id of any memory it
   * superseded (or {@code null}), whether a vectorization outbox row was enqueued, and whether this
   * call inserted the memory row rather than reusing an idempotent existing row.
   */
  record StoreOutcome(Memory stored, String supersededId, boolean enqueuedVector, boolean inserted) {
  }

  /** Changes at the profile's outside sources: pending comparisons first, then newest. {@code cursor} comes from the last page. */
  default SourceChangeResponse.Page sourceChanges(String profileId, String source, Collection<String> states, Boolean pending, Instant from,
                                                  Instant to, String cursor, int limit) {
    return new SourceChangeResponse.Page(List.of(), null);
  }

  default List<SourceChangeResponse.Counts> sourceChangeCounts(String profileId, Instant since) {
    return List.of();
  }

  default SourceChangeResponse.Comparison sourceChange(String profileId, String id) {
    throw new UnsupportedOperationException("sourceChange(...) not implemented");
  }

  /** Says what a decision would do, without writing. Fails when the comparison is not the one the person saw. */
  default SourceChangeResponse.Preview previewSourceChange(String profileId, String id, SourceChangeRequest request) {
    throw new UnsupportedOperationException("previewSourceChange(...) not implemented");
  }

  /** Carries out exactly what was previewed; repeating the same request returns the first result. */
  default SourceChangeResponse.Applied applySourceChange(String profileId, String id, SourceChangeRequest request) {
    throw new UnsupportedOperationException("applySourceChange(...) not implemented");
  }
}
