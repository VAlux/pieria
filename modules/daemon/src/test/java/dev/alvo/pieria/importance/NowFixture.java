package dev.alvo.pieria.importance;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import org.flywaydb.core.Flyway;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/**
 * A temp-file SQLite store, migrated by Flyway, with the Now and attention services over it. Dates
 * are read in UTC so the tests do not depend on the machine's zone.
 */
public final class NowFixture implements AutoCloseable {

  /**
   * The moment the tests read the screen at. It is later than any moment a test stores a memory, so
   * what a test stores has started by then, whatever the wall clock says.
   */
  public static final String AS_OF = "2030-06-15T12:00:00Z";
  public static final Instant AS_OF_INSTANT = Instant.parse(AS_OF);

  private static final Instant ASSESSED_AT = Instant.parse("2026-12-01T09:00:00Z");

  public final SqliteMemoryStore store;
  public final NowService now;
  public final AttentionService attention;
  private final Path dbFile;
  private final HikariDataSource dataSource;

  public NowFixture() throws Exception {
    dbFile = Files.createTempFile("pieria-now-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    var props = new ImportanceProperties("", 3, 2, 7, "UTC", 20, 3, 5000L, true);
    var config = new EffectiveConfigResolver(new PieriaProperties(null, null, null, null, null, null), store,
      WikiProperties.DEFAULT, SleepProperties.DEFAULT, props);
    now = new NowService(store, config);
    attention = new AttentionService(store, config, now);
  }

  public Profile profile(String name) {
    return store.getOrCreateProfile(name);
  }

  public Profile child(String name, Profile parent) {
    return store.createProfile(name, parent.id());
  }

  /** Stores a fact, which queues it for assessment. */
  public String fact(Profile profile, String content) {
    return store.store(profile.id(), Memory.of(MemoryType.FACT, content, "s", null, null)).stored().id();
  }

  /** Stores a fact whose validity starts at {@code from} and ends at {@code to} (null: open). */
  public String factValid(Profile profile, String content, Instant from, Instant to) {
    return store.store(profile.id(), Memory.of(MemoryType.FACT, content, "s", null, null).withValidity(from, to, null))
      .stored().id();
  }

  /** Stores a fact under a topic key; a later one with the same key supersedes the earlier. */
  public String keyed(Profile profile, String content, String topicKey) {
    return store.store(profile.id(), Memory.of(MemoryType.FACT, content, "s", topicKey, null)).stored().id();
  }

  /** Stores a model's judgement of a memory. */
  public void assess(Profile profile, String memoryId, Importance importance, Anchor anchor) {
    store.saveAssessment(new Assessment(memoryId, profile.id(), importance, anchor, "because", "local", "qwen", "primary", "ollama", "hash",
      ASSESSED_AT));
  }

  public static Anchor deadline(String day) {
    return new Anchor(AnchorKind.DEADLINE, AnchorStatus.RESOLVED, day, AnchorPrecision.DAY, null);
  }

  public static Anchor scheduled(String day) {
    return new Anchor(AnchorKind.SCHEDULED, AnchorStatus.RESOLVED, day, AnchorPrecision.DAY, null);
  }

  @Override
  public void close() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }
}
