package dev.alvo.pieria.storage;


import dev.alvo.pieria.config.DataSourceConfig.VecCapability;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.model.slots.ModelSlotRegistry;
import dev.alvo.pieria.tools.Hash;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * step 2/3: programmatically creates the {@code memories_vec} (sqlite-vec {@code vec0})
 * virtual table at startup and backfills it from existing embedding BLOBs.
 *
 * <p>The {@code vec0} table requires the native extension. Flyway creates the model metadata,
 * which applies to the embedding BLOBs even when sqlite-vec is unavailable.
 *
 * <p>Vectors from a different model or an unlabelled index are queued for regeneration. Equal
 * dimensions alone do not make embeddings comparable. That check runs before the HTTP port binds,
 * so no recall can mix two models; it rebuilds {@code memories_vec} rather than deleting its rows,
 * because deleting tens of thousands of vec0 rows took most of a minute and the daemon looked dead.
 * The backfill only adds missing rows, so it waits until the daemon is serving.
 *
 * <p>If the configured embedding dimension conflicts with an already-existing {@code memories_vec}
 * of a different width, startup fails with a clear error (re-embedding the store at a new width is
 * an explicit, deliberate operation — see / 18).
 */
@Component
@DependsOnDatabaseInitialization
public class SqliteVectorIndex {

  private static final Logger log = LoggerFactory.getLogger(SqliteVectorIndex.class);
  private static final Pattern FLOAT_WIDTH = Pattern.compile("FLOAT\\s*\\[\\s*(\\d+)\\s*]", Pattern.CASE_INSENSITIVE);

  private final JdbcClient jdbc;
  private final VecCapability vecCapability;
  private final int dimension;
  private final String modelIdentity;
  private final TransactionTemplate writes;
  private final MemoryStore store;

  public SqliteVectorIndex(JdbcClient jdbc,
                           VecCapability vecCapability,
                           ModelSlotRegistry models,
                           MemoryStore store,
                           PlatformTransactionManager transactions) {
    this.jdbc = jdbc;
    this.vecCapability = vecCapability;
    ModelSlotRegistry.EmbeddingSpec embedding = models.runningEmbedding();
    this.dimension = embedding.dimension();
    var provider = embedding.provider();
    this.modelIdentity = Hash.hash128(provider.baseUrl(), "\n", provider.dialect().wire(),
      "\n", embedding.model(), "\n", Integer.toString(dimension));
    this.writes = new TransactionTemplate(transactions);
    this.store = store;
  }

  @PostConstruct
  public void initialize() {
    writes.executeWithoutResult(_ -> {
      if (vecCapability.isLoaded()) {
        verifyDimensionOrFail();
        createVectorTable();
      }
      reconcileModel();
      if (vecCapability.isLoaded() && !jdbc.sql("SELECT EXISTS (SELECT 1 FROM embedding_index WHERE vec_identity = ?)")
        .param(modelIdentity).query(Boolean.class).single()) {
        jdbc.sql("DROP TABLE memories_vec").update();
        createVectorTable();
        jdbc.sql("UPDATE embedding_index SET vec_identity = ? WHERE id = 1").param(modelIdentity).update();
      }
    });
  }

  @EventListener(ApplicationReadyEvent.class)
  public void backfillAfterStartup() {
    if (vecCapability.isLoaded()) {
      int backfilled = store.backfillVectors();
      log.info("memories_vec ready (dimension {}); backfilled {} existing vectors.", dimension, backfilled);
    }
  }

  private void createVectorTable() {
    jdbc.sql("CREATE VIRTUAL TABLE IF NOT EXISTS memories_vec USING vec0("
      + "memory_id TEXT PRIMARY KEY, embedding FLOAT[" + dimension + "])").update();
  }

  private void reconcileModel() {
    String previous = jdbc.sql("SELECT model_identity FROM embedding_index WHERE id = 1")
      .query(String.class).optional().orElse(null);
    if (modelIdentity.equals(previous)) {
      return;
    }
    String now = TemporalSnapshot.timestamp(Instant.now());
    jdbc.sql("""
      INSERT INTO vectorization_outbox(memory_id, enqueued_at, attempts)
      SELECT id, ?, 0 FROM memories WHERE type <> 'task' AND forgotten = 0
      ON CONFLICT(memory_id) DO UPDATE SET attempts = 0
      """).param(now).update();
    int invalidated = jdbc.sql("UPDATE memories SET embedding = NULL WHERE embedding IS NOT NULL").update();
    jdbc.sql("""
      INSERT INTO cluster_dirty(profile_id, cluster_id, reason, recorded_at)
      SELECT DISTINCT c.profile_id, c.id, 'embedding_model', ?
      FROM cluster_claims claim JOIN cluster_syntheses s ON s.id = claim.synthesis_id
      JOIN clusters c ON c.id = s.cluster_id WHERE claim.embedding IS NOT NULL
      ON CONFLICT(profile_id, cluster_id) DO NOTHING
      """).param(now).update();
    jdbc.sql("UPDATE cluster_claims SET embedding = NULL WHERE embedding IS NOT NULL").update();
    jdbc.sql("""
      INSERT INTO embedding_index(id, model_identity) VALUES (1, ?)
      ON CONFLICT(id) DO UPDATE SET model_identity = excluded.model_identity, vec_identity = NULL
      """).param(modelIdentity).update();
    if (invalidated > 0) {
      log.info("Queued {} existing embeddings for regeneration after an embedding model change.", invalidated);
    }
  }

  /**
   * If a {@code memories_vec} table already exists with a different {@code FLOAT[n]} width than the
   * configured dimension, fail fast: silently mixing widths would corrupt KNN results.
   */
  private void verifyDimensionOrFail() {
    Optional<String> existingDdl = jdbc.sql(
        "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'memories_vec'")
      .query(String.class)
      .optional();
    if (existingDdl.isEmpty() || existingDdl.get() == null) {
      return;
    }
    Matcher matcher = FLOAT_WIDTH.matcher(existingDdl.get());
    if (matcher.find()) {
      int existing = Integer.parseInt(matcher.group(1));
      if (existing != dimension) {
        throw new IllegalStateException(
          "Embedding dimension mismatch: memories_vec was created with FLOAT[" + existing
            + "] but the embedding slot's width is " + dimension
            + ". Re-embedding at a new width is a deliberate operation; drop memories_vec and "
            + "re-vectorize, or restore the original dimension.");
      }
    }
  }
}
