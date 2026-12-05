package dev.alvo.pieria.profile;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.documents.DocumentFiles;
import dev.alvo.pieria.documents.DocumentWorker;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.sleep.SleepStamp;
import dev.alvo.pieria.harvest.HarvestSourceService;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.task.TaskRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Recalled memories carry the sleep stamp of the profile that owns them: a one-profile recall reads
 * its stamps from the requested profile, a recall over a subtree from each candidate's owner.
 */
class ProfileServiceRecallSleepTests {
  private static final Instant SLEPT = Instant.parse("2026-11-30T03:12:00Z");

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;
  private ProfileService service;
  private String parent;
  private String child;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-profile-recall-sleep-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
    service = new ProfileService(store, new StaticListableBeanFactory().getBeanProvider(HarvestSourceService.class),
      new DocumentWorker(null, null, new TaskRegistry()), mock(DocumentFiles.class));
    parent = store.getOrCreateProfile("parent").id();
    child = store.createProfile("child", parent).id();
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private Memory memory(String profileId, String content) {
    return store.insertMemory(profileId, new Memory(null, "s", MemoryType.FACT, content, null, null, false, "{}", null,
      SLEPT.minusSeconds(60)));
  }

  private void sleep(String profileId, Memory memory, String runId) {
    store.stampSlept(profileId, List.of(memory.id()), SLEPT, runId);
  }

  @Test
  void aOneProfileRecallReadsStampsFromTheRequestedProfile() {
    Memory slept = memory(parent, "slept fact");
    Memory fresh = memory(parent, "fresh fact");
    sleep(parent, slept, "run-1");

    var stamps = service.recallSleepStamps("parent",
      List.of(new RecallCandidate(slept, 1, "rrf:fts", null), new RecallCandidate(fresh, 1, "rrf:fts", null)));

    assertThat(stamps).containsOnlyKeys(slept.id());
    assertThat(stamps.get(slept.id())).isEqualTo(new SleepStamp(SLEPT, "run-1"));
  }

  @Test
  void aSubtreeRecallReadsEachStampFromTheMemorysOwner() {
    Memory own = memory(parent, "own fact");
    Memory childs = memory(child, "child fact");
    sleep(parent, own, "run-p");
    sleep(child, childs, "run-c");

    var stamps = service.recallSleepStamps("parent",
      List.of(new RecallCandidate(own, 1, "rrf:fts", "parent"), new RecallCandidate(childs, 1, "rrf:fts", "child")));

    assertThat(stamps.get(own.id())).isEqualTo(new SleepStamp(SLEPT, "run-p"));
    assertThat(stamps.get(childs.id())).as("read from the child, which owns it").isEqualTo(new SleepStamp(SLEPT, "run-c"));
    assertThat(service.sleepStamps("parent", List.of(childs.id())))
      .as("the requested profile alone does not hold the child's stamp").isEmpty();
  }

  @Test
  void aRecallWithNoCandidatesHasNoStamps() {
    assertThat(service.recallSleepStamps("parent", List.of())).isEmpty();
  }
}
