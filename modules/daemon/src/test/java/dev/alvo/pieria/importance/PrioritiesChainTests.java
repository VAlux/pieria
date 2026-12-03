package dev.alvo.pieria.importance;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.storage.SqliteMemoryStore;
import dev.alvo.pieria.tools.Hash;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The priorities notes a space's judgement sees, over a real temp-file SQLite store. */
class PrioritiesChainTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteMemoryStore store;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-priorities-chain-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    store = new SqliteMemoryStore(JdbcClient.create(dataSource));
  }

  @AfterEach
  void tearDown() throws Exception {
    if (dataSource != null) {
      dataSource.close();
    }
    if (dbFile != null) {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
      Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
    }
  }

  private PrioritiesChain chain(String globalNote) {
    ImportanceProperties global = new ImportanceProperties(globalNote, 3, 2, 7, "", 20, 3, 5000L, true);
    EffectiveConfigResolver resolver = new EffectiveConfigResolver(
      new PieriaProperties(null, null, null, null, null, null, null), store, WikiProperties.DEFAULT,
      SleepProperties.DEFAULT, global);
    return new PrioritiesChain(store, resolver);
  }

  private void note(Profile profile, String text) {
    store.putProfileConfig(profile.id(), "{\"importance\":{\"priorities\":\"" + text + "\"}}");
  }

  @Test
  void ownNoteThenAncestorsNearestFirstThenGlobal() {
    Profile health = store.createProfile("health");
    Profile family = store.createProfile("family", health.id());
    Profile work = store.createProfile("work", family.id());
    note(health, "Health");
    note(family, "Family");
    note(work, "Work");

    assertThat(chain("Money").forProfile(work.id())).containsExactly("Work", "Family", "Health", "Money");
  }

  @Test
  void blankAndRepeatedNotesAreSkipped() {
    Profile parent = store.createProfile("parent");
    Profile child = store.createProfile("child", parent.id());
    note(parent, "Money");
    note(child, "   ");

    assertThat(chain("Money").forProfile(child.id())).containsExactly("Money");
    assertThat(chain("").forProfile(child.id())).containsExactly("Money");
  }

  @Test
  void aSpaceWithNoNotesAndNoGlobalNoteHasAnEmptyChain() {
    Profile solo = store.createProfile("solo");

    assertThat(chain("").forProfile(solo.id())).isEmpty();
  }

  @Test
  void aCorruptStoredRowCountsAsNoNote() {
    Profile parent = store.createProfile("parent");
    Profile child = store.createProfile("child", parent.id());
    store.putProfileConfig(child.id(), "{not json");
    note(parent, "Family");

    assertThat(chain("Money").forProfile(child.id())).containsExactly("Family", "Money");
  }

  @Test
  void anUnknownProfileFallsBackToTheGlobalNote() {
    assertThat(chain("Money").forProfile("missing")).containsExactly("Money");
  }

  @Test
  void theHashIsNullForAnEmptyChainElseTheSha256OfTheJoinedNotes() {
    assertThat(PrioritiesChain.hash(List.of())).isNull();
    assertThat(PrioritiesChain.hash(List.of("A", "B")))
      .isEqualTo(Hash.sha256Hex("A\n\nB".getBytes(StandardCharsets.UTF_8)))
      .isNotEqualTo(PrioritiesChain.hash(List.of("B", "A")));
  }
}
