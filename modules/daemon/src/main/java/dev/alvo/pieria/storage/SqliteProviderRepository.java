package dev.alvo.pieria.storage;

import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.ProviderRepository;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.StoredAssignment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** SQLite storage of saved providers and slot assignments. API keys are stored in clear: the file is local. */
@Repository
public class SqliteProviderRepository implements ProviderRepository {

  private static final String PROVIDER_COLUMNS = "id, name, dialect, base_url, api_key, api_version,"
    + " max_concurrent_calls";

  private final JdbcClient jdbc;
  private final TransactionTemplate tx;

  public SqliteProviderRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(transactionManager);
  }

  @Override
  public boolean hasProviders() {
    return jdbc.sql("SELECT EXISTS (SELECT 1 FROM providers)").query(Boolean.class).single();
  }

  @Override
  public List<ProviderConnection> providers() {
    return jdbc.sql("SELECT " + PROVIDER_COLUMNS + " FROM providers ORDER BY name")
      .query(SqliteProviderRepository::mapProvider).list();
  }

  @Override
  public Optional<ProviderConnection> provider(String id) {
    return jdbc.sql("SELECT " + PROVIDER_COLUMNS + " FROM providers WHERE id = ?").param(id)
      .query(SqliteProviderRepository::mapProvider).optional();
  }

  @Override
  public ProviderConnection insertProvider(ProviderConnection p) {
    return tx.execute(_ -> insert(p));
  }

  @Override
  public ProviderConnection updateProvider(ProviderConnection p) {
    int rows = jdbc.sql("""
        UPDATE providers SET name = ?, dialect = ?, base_url = ?, api_key = ?, api_version = ?, \
        max_concurrent_calls = ?, updated_at = ? WHERE id = ?""")
      .params(p.name(), p.dialect().wire(), p.baseUrl(), nullToEmpty(p.apiKey()), nullToEmpty(p.apiVersion()),
        p.maxConcurrentCalls(), Instant.now().toString(), p.id())
      .update();
    if (rows == 0) {
      throw new IllegalArgumentException("unknown provider: " + p.id());
    }
    return p;
  }

  @Override
  public void deleteProvider(String id) {
    tx.executeWithoutResult(_ -> {
      List<String> references = jdbc.sql(
          "SELECT slot || '/' || role || '/' || state FROM slot_assignments WHERE provider_id = ? ORDER BY 1")
        .param(id).query(String.class).list();
      if (!references.isEmpty()) {
        throw new IllegalStateException("provider " + id + " is still used by " + references);
      }
      jdbc.sql("DELETE FROM providers WHERE id = ?").param(id).update();
    });
  }

  @Override
  public List<StoredAssignment> assignments() {
    return jdbc.sql("""
        SELECT slot, role, state, provider_id, model, disabled_effort, enabled_effort, input_price, \
        output_price, embedding_dimension FROM slot_assignments ORDER BY slot, role, state""")
      .query(SqliteProviderRepository::mapAssignment).list();
  }

  @Override
  public void putAssignment(ModelAssignment a, boolean pending) {
    tx.executeWithoutResult(_ -> upsert(a, pending));
  }

  @Override
  public void removeAssignment(Slot slot, SlotRole role, boolean pending) {
    jdbc.sql("DELETE FROM slot_assignments WHERE slot = ? AND role = ? AND state = ?")
      .params(slot.wire(), role.wire(), state(pending)).update();
  }

  @Override
  public boolean promotePending() {
    return Boolean.TRUE.equals(tx.execute(_ -> {
      int pending = jdbc.sql("SELECT COUNT(*) FROM slot_assignments WHERE state = 'pending'")
        .query(Integer.class).single();
      if (pending == 0) {
        return false;
      }
      // A pending row replaces the running row of the same slot and role.
      jdbc.sql("""
          DELETE FROM slot_assignments WHERE state = 'running' AND EXISTS ( \
          SELECT 1 FROM slot_assignments n WHERE n.state = 'pending' \
          AND n.slot = slot_assignments.slot AND n.role = slot_assignments.role)""").update();
      jdbc.sql("UPDATE slot_assignments SET state = 'running' WHERE state = 'pending'").update();
      return true;
    }));
  }

  @Override
  public void seed(ProviderConnection provider, List<ModelAssignment> primaries) {
    tx.executeWithoutResult(_ -> {
      insert(provider);
      for (ModelAssignment a : primaries) {
        upsert(a, false);
      }
    });
  }

  private ProviderConnection insert(ProviderConnection p) {
    String id = p.id() == null || p.id().isBlank() ? UUID.randomUUID().toString() : p.id();
    String now = Instant.now().toString();
    jdbc.sql("""
        INSERT INTO providers (id, name, dialect, base_url, api_key, api_version, max_concurrent_calls, \
        created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
      .params(id, p.name(), p.dialect().wire(), p.baseUrl(), nullToEmpty(p.apiKey()), nullToEmpty(p.apiVersion()),
        p.maxConcurrentCalls(), now, now)
      .update();
    return new ProviderConnection(id, p.name(), p.dialect(), p.baseUrl(), nullToEmpty(p.apiKey()),
      nullToEmpty(p.apiVersion()), p.maxConcurrentCalls());
  }

  private void upsert(ModelAssignment a, boolean pending) {
    // SQLite does not enforce REFERENCES here, so the provider is checked explicitly.
    boolean known = jdbc.sql("SELECT EXISTS (SELECT 1 FROM providers WHERE id = ?)").param(a.providerId())
      .query(Boolean.class).single();
    if (!known) {
      throw new IllegalArgumentException("unknown provider: " + a.providerId());
    }
    jdbc.sql("""
        INSERT INTO slot_assignments (slot, role, state, provider_id, model, disabled_effort, enabled_effort, \
        input_price, output_price, embedding_dimension, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) \
        ON CONFLICT (slot, role, state) DO UPDATE SET provider_id = excluded.provider_id, \
        model = excluded.model, disabled_effort = excluded.disabled_effort, \
        enabled_effort = excluded.enabled_effort, input_price = excluded.input_price, \
        output_price = excluded.output_price, embedding_dimension = excluded.embedding_dimension, \
        updated_at = excluded.updated_at""")
      .params(a.slot().wire(), a.role().wire(), state(pending), a.providerId(), a.model(),
        nullToEmpty(a.disabledEffort()), nullToEmpty(a.enabledEffort()), a.inputPricePerMillion(),
        a.outputPricePerMillion(), a.embeddingDimension(), Instant.now().toString())
      .update();
  }

  private static String state(boolean pending) {
    return pending ? "pending" : "running";
  }

  private static String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  private static ProviderConnection mapProvider(ResultSet rs, int row) throws SQLException {
    return new ProviderConnection(rs.getString("id"), rs.getString("name"),
      ProviderDialect.fromWire(rs.getString("dialect")), rs.getString("base_url"), rs.getString("api_key"),
      rs.getString("api_version"), rs.getInt("max_concurrent_calls"));
  }

  private static StoredAssignment mapAssignment(ResultSet rs, int row) throws SQLException {
    int dimension = rs.getInt("embedding_dimension");
    Integer width = rs.wasNull() ? null : dimension;
    return new StoredAssignment(new ModelAssignment(Slot.fromWire(rs.getString("slot")),
      SlotRole.fromWire(rs.getString("role")), rs.getString("provider_id"), rs.getString("model"),
      rs.getString("disabled_effort"), rs.getString("enabled_effort"), rs.getDouble("input_price"),
      rs.getDouble("output_price"), width), "pending".equals(rs.getString("state")));
  }
}
