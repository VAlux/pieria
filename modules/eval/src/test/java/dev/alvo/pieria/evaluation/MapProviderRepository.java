package dev.alvo.pieria.evaluation;

import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderRepository;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.StoredAssignment;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Saved providers and assignments held in memory, so a {@code ModelSlotRegistry} can run without a
 * database in these tests.
 */
final class MapProviderRepository implements ProviderRepository {

  private final Map<String, ProviderConnection> providers = new LinkedHashMap<>();
  private final Map<String, StoredAssignment> assignments = new LinkedHashMap<>();

  @Override
  public synchronized boolean hasProviders() {
    return !providers.isEmpty();
  }

  @Override
  public synchronized List<ProviderConnection> providers() {
    return providers.values().stream().sorted(Comparator.comparing(ProviderConnection::name)).toList();
  }

  @Override
  public synchronized Optional<ProviderConnection> provider(String id) {
    return Optional.ofNullable(providers.get(id));
  }

  @Override
  public synchronized ProviderConnection insertProvider(ProviderConnection p) {
    String id = p.id() == null ? UUID.randomUUID().toString() : p.id();
    ProviderConnection saved = new ProviderConnection(id, p.name(), p.dialect(), p.baseUrl(), p.apiKey(),
      p.apiVersion(), p.maxConcurrentCalls());
    providers.put(id, saved);
    return saved;
  }

  @Override
  public synchronized ProviderConnection updateProvider(ProviderConnection p) {
    providers.put(p.id(), p);
    return p;
  }

  @Override
  public synchronized void deleteProvider(String id) {
    providers.remove(id);
  }

  @Override
  public synchronized List<StoredAssignment> assignments() {
    return List.copyOf(assignments.values());
  }

  @Override
  public synchronized void putAssignment(ModelAssignment a, boolean pending) {
    assignments.put(key(a.slot(), a.role(), pending), new StoredAssignment(a, pending));
  }

  @Override
  public synchronized void removeAssignment(Slot slot, SlotRole role, boolean pending) {
    assignments.remove(key(slot, role, pending));
  }

  @Override
  public synchronized boolean promotePending() {
    List<StoredAssignment> pending = assignments.values().stream().filter(StoredAssignment::pending).toList();
    for (StoredAssignment row : pending) {
      ModelAssignment a = row.assignment();
      assignments.remove(key(a.slot(), a.role(), true));
      assignments.put(key(a.slot(), a.role(), false), new StoredAssignment(a, false));
    }
    return !pending.isEmpty();
  }

  @Override
  public synchronized void seed(ProviderConnection provider, List<ModelAssignment> primaries) {
    insertProvider(provider);
    primaries.forEach(a -> putAssignment(a, false));
  }

  private static String key(Slot slot, SlotRole role, boolean pending) {
    return slot.wire() + "/" + role.wire() + "/" + pending;
  }
}
