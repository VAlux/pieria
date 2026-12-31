package dev.alvo.pieria.storage;

import dev.alvo.pieria.domain.code.CodeCheckout;
import dev.alvo.pieria.domain.code.CodeEdge;
import dev.alvo.pieria.domain.code.CodeFile;
import dev.alvo.pieria.domain.code.CodeModule;
import dev.alvo.pieria.domain.code.CodeSymbol;
import dev.alvo.pieria.domain.code.EdgeConfidence;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Persistence seam for the Phase 13 source-code intelligence substrate. A sibling to
 * {@link MemoryStore} (not part of it, to keep that interface focused), implemented over the same
 * SQLite datasource so writes participate in the same Spring transaction when an orchestrating
 * service method is {@code @Transactional} — the atomic file replace, the derived-memory write, and
 * the {@code Entity}/{@code Edge} projection then commit together.
 */
public interface CodeIndexStore {

  /**
   * Upsert a module (insert-or-ignore on its content-addressed id).
   */
  CodeModule upsertCodeModule(String profileId, CodeModule module);

  /**
   * Upsert a file row (insert-or-replace so content_hash/loc/indexedAt refresh in place).
   */
  CodeFile upsertCodeFile(String profileId, CodeFile file);

  /**
   * Upsert a symbol (insert-or-ignore on its content-addressed id).
   */
  CodeSymbol upsertCodeSymbol(String profileId, CodeSymbol symbol);

  /**
   * Upsert an edge (insert-or-ignore on its content-addressed id).
   */
  CodeEdge upsertCodeEdge(String profileId, CodeEdge edge);

  /**
   * The stored {@code content_hash} for a file path, or empty when the path is not yet indexed.
   * The daemon compares this to the incoming hash to skip unchanged files.
   */
  Optional<String> fileContentHash(String profileId, String repoRelPath);

  /**
   * Whether the stored substrate for this file can produce a derived {@code code:file:} memory:
   * at least one symbol, or at least one relation projected by the code indexer. Used to distinguish
   * a legitimately memory-less unchanged file from an incomplete index that needs repair.
   */
  default boolean hasRecallableFileStructure(String profileId, String repoRelPath) {
    return false;
  }

  /**
   * Atomically re-index one file: upsert the file row, delete its prior symbols and edges, and
   * insert the new sets — all in one transaction. Symbol/edge {@code fileId}/{@code profileId} are
   * filled from {@code file} when null.
   */
  void replaceFileIndex(String profileId, CodeFile file, List<CodeSymbol> symbols, List<CodeEdge> edges);

  /** Whether an indexed file also has what a dependency compares. A file indexed before that existed is read once more. */
  default boolean isObservable(String profileId, String repoRelPath) {
    return true;
  }

  /**
   * Records that {@code repoRelPath} was just read in {@code repository}, changed or not, and what that means for the
   * dependencies on it. {@code bodyHashes} are by symbol id and only given for a file that was parsed.
   */
  default void observeFile(String profileId, String repository, String repoRelPath, Map<String, String> bodyHashes) {
  }

  /** Keeps what the last parse of a file showed; it is not {@code complete} when a syntax error may have hidden symbols. */
  default void recordParse(String profileId, String repoRelPath, boolean complete) {
  }

  /**
   * The repository id of the checkout at {@code root}. A folder not seen before continues the last scanned checkout with the
   * same {@code remote} whose folder is {@code gone}, links included. Without one it is a new repository.
   */
  default String openCheckout(String profileId, String root, String remote, Predicate<String> gone) {
    return "";
  }

  /** The checkouts the profile scanned, by folder. */
  default List<CodeCheckout> checkouts(String profileId) {
    return List.of();
  }

  /**
   * Records the end of a complete scan of {@code repository}, begun at {@code started}: {@code read} are the paths it indexed and {@code gone}
   * confirms that a path does not exist there.
   */
  default void observeScan(String profileId, String repository, Instant started, Set<String> read, Predicate<String> gone) {
  }

  /**
   * FTS over {@code code_symbols_fts}; matched query is sanitized so it cannot raise an FTS error.
   */
  List<CodeSymbol> searchSymbolsFts(String profileId, String matchQuery, int limit);

  /**
   * Symbols whose {@code name} is in {@code names} (used to seed the code-graph channel).
   */
  List<CodeSymbol> findSymbolsByName(String profileId, List<String> names, int limit);

  /**
   * Symbols whose {@code qualified_name} is in {@code qualifiedNames}.
   */
  List<CodeSymbol> findSymbolsByQualifiedName(String profileId, List<String> qualifiedNames, int limit);

  /**
   * Symbols by id, preserving the input order (used to resolve a traversal back to symbols).
   */
  List<CodeSymbol> findSymbolsByIds(String profileId, List<String> ids, int limit);

  /**
   * Expand the code-edge neighborhood of {@code seedSymbolIds} up to {@code depth} hops, bounded by
   * {@code fanout} newly-discovered symbols per hop, traversing only edges whose confidence rank is
   * {@code >= minConfidence.rank()} and which resolve to a known symbol. Returns reached symbol ids
   * in BFS order (seeds first), deduped.
   */
  List<String> symbolNeighborhood(
    String profileId, List<String> seedSymbolIds, int depth, int fanout, EdgeConfidence minConfidence);

  /**
   * All edges touching any of {@code symbolIds} (as source or resolved target), each joined with
   * its endpoint symbols, filtered to confidences {@code >= minConfidence.rank()}, resolved edges
   * first in deterministic order, capped at {@code limit}. Feeds the ephemeral code-graph evidence
   * of recall (relation-general: callers/callees, extends, implements, references alike).
   */
  List<EdgeEvidence> findEdgesTouching(
    String profileId, List<String> symbolIds, EdgeConfidence minConfidence, int limit);

  /**
   * Whether any file has been indexed for this profile.
   */
  boolean isCodeIndexPresent(String profileId);

  /** The indexed path of the one module that {@code name} is or ends, or {@code name} itself when that isn't certain. */
  default String canonicalModule(String profileId, String name) {
    return name;
  }

  /**
   * Aggregate counts for the status surface.
   */
  CodeIndexCounts counts(String profileId);

  /**
   * A code edge with its hydrated endpoints; {@code dst} is null when the target is unresolved.
   */
  record EdgeEvidence(CodeEdge edge, CodeSymbol src, CodeSymbol dst) {
  }

  /**
   * Code-index size for {@code GET /code/status}.
   */
  record CodeIndexCounts(long files, long symbols, long resolvedEdges, long heuristicEdges) {
    public long edges() {
      return resolvedEdges + heuristicEdges;
    }
  }
}
