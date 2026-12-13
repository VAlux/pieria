package dev.alvo.pieria.storage;

import com.zaxxer.hikari.HikariDataSource;
import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.StoredAssignment;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Provider and slot assignment storage over a real temp-file SQLite database. */
class SqliteProviderRepositoryTests {

  private Path dbFile;
  private HikariDataSource dataSource;
  private SqliteProviderRepository repository;

  @BeforeEach
  void setUp() throws Exception {
    dbFile = Files.createTempFile("pieria-provider-repo-test-", ".db");
    dataSource = DataSourceBuilder.create()
      .type(HikariDataSource.class)
      .driverClassName("org.sqlite.JDBC")
      .url("jdbc:sqlite:" + dbFile.toAbsolutePath())
      .build();
    dataSource.setConnectionInitSql("PRAGMA journal_mode=WAL");
    Flyway.configure().dataSource(dataSource).load().migrate();
    repository = new SqliteProviderRepository(JdbcClient.create(dataSource),
      new DataSourceTransactionManager(dataSource));
  }

  @AfterEach
  void tearDown() throws Exception {
    dataSource.close();
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-wal"));
    Files.deleteIfExists(Path.of(dbFile.toAbsolutePath() + "-shm"));
  }

  private static ProviderConnection provider(String name) {
    return new ProviderConnection(null, name, ProviderDialect.OPENAI, "http://127.0.0.1:11434", "secret-key",
      "2024-10-21", 8);
  }

  private static ModelAssignment embedding(String providerId, String model, int width) {
    return new ModelAssignment(Slot.EMBEDDING, SlotRole.PRIMARY, providerId, model, "", "", 0.0, 0.0, width);
  }

  @Test
  void insertThenReadRoundTripsEveryField() {
    assertThat(repository.hasProviders()).isFalse();

    ProviderConnection saved = repository.insertProvider(provider("ollama"));

    assertThat(saved.id()).isNotBlank();
    assertThat(repository.hasProviders()).isTrue();
    assertThat(repository.provider(saved.id())).contains(saved);
    assertThat(repository.providers()).containsExactly(saved);
    assertThat(saved.name()).isEqualTo("ollama");
    assertThat(saved.dialect()).isEqualTo(ProviderDialect.OPENAI);
    assertThat(saved.baseUrl()).isEqualTo("http://127.0.0.1:11434");
    assertThat(saved.apiKey()).isEqualTo("secret-key");
    assertThat(saved.apiVersion()).isEqualTo("2024-10-21");
    assertThat(saved.maxConcurrentCalls()).isEqualTo(8);

    ProviderConnection updated = new ProviderConnection(saved.id(), "renamed", ProviderDialect.AZURE,
      "https://x.example", "k2", "v2", 3);
    repository.updateProvider(updated);
    assertThat(repository.provider(saved.id())).contains(updated);

    repository.deleteProvider(saved.id());
    assertThat(repository.hasProviders()).isFalse();
  }

  @Test
  void providerNamesAreUnique() {
    repository.insertProvider(provider("ollama"));

    assertThatThrownBy(() -> repository.insertProvider(provider("ollama"))).isInstanceOf(Exception.class);
    assertThat(repository.providers()).hasSize(1);
  }

  @Test
  void pendingAndRunningAssignmentsCoexistAndPromote() {
    ProviderConnection saved = repository.insertProvider(provider("ollama"));
    repository.putAssignment(embedding(saved.id(), "mxbai", 1024), false);
    repository.putAssignment(embedding(saved.id(), "nomic", 768), true);

    assertThat(repository.assignments()).hasSize(2);

    assertThat(repository.promotePending()).isTrue();

    List<StoredAssignment> after = repository.assignments();
    assertThat(after).hasSize(1);
    assertThat(after.getFirst().pending()).isFalse();
    assertThat(after.getFirst().assignment().slot()).isEqualTo(Slot.EMBEDDING);
    assertThat(after.getFirst().assignment().role()).isEqualTo(SlotRole.PRIMARY);
    assertThat(after.getFirst().assignment().model()).isEqualTo("nomic");
    assertThat(after.getFirst().assignment().embeddingDimension()).isEqualTo(768);
    assertThat(repository.promotePending()).isFalse();
  }

  @Test
  void seedIsAtomic() {
    ModelAssignment orphan = embedding("no-such-provider", "mxbai", 1024);

    assertThatThrownBy(() -> repository.seed(provider("ollama"), List.of(orphan)))
      .isInstanceOf(IllegalArgumentException.class);

    assertThat(repository.hasProviders()).isFalse();
    assertThat(repository.assignments()).isEmpty();
  }

  @Test
  void deleteReferencedProviderIsRefused() {
    ProviderConnection saved = repository.insertProvider(provider("ollama"));
    repository.putAssignment(embedding(saved.id(), "mxbai", 1024), true);

    assertThatThrownBy(() -> repository.deleteProvider(saved.id()))
      .isInstanceOf(IllegalStateException.class)
      .hasMessageContaining("embedding/primary/pending");
    assertThat(repository.provider(saved.id())).isPresent();

    repository.removeAssignment(Slot.EMBEDDING, SlotRole.PRIMARY, true);
    repository.deleteProvider(saved.id());
    assertThat(repository.provider(saved.id())).isEmpty();
  }
}
