package dev.alvo.pieria.model.slots;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * A {@link ProviderRepository} held in memory, with the same rules as the SQLite one: unknown
 * providers are refused, a referenced provider cannot be deleted, and a pending row replaces its
 * running row on promotion.
 */
public class InMemoryProviderRepository implements ProviderRepository {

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
    String id = p.id() == null || p.id().isBlank() ? UUID.randomUUID().toString() : p.id();
    boolean taken = providers.values().stream().anyMatch(existing -> existing.name().equals(p.name()));
    if (taken) {
      throw new IllegalStateException("provider name taken: " + p.name());
    }
    ProviderConnection saved = new ProviderConnection(id, p.name(), p.dialect(), p.baseUrl(),
      p.apiKey() == null ? "" : p.apiKey(), p.apiVersion() == null ? "" : p.apiVersion(), p.maxConcurrentCalls());
    providers.put(id, saved);
    return saved;
  }

  @Override
  public synchronized ProviderConnection updateProvider(ProviderConnection p) {
    if (!providers.containsKey(p.id())) {
      throw new IllegalArgumentException("unknown provider: " + p.id());
    }
    providers.put(p.id(), p);
    return p;
  }

  @Override
  public synchronized void deleteProvider(String id) {
    boolean referenced = assignments.values().stream().anyMatch(a -> a.assignment().providerId().equals(id));
    if (referenced) {
      throw new IllegalStateException("provider " + id + " is still used");
    }
    providers.remove(id);
  }

  @Override
  public synchronized List<StoredAssignment> assignments() {
    return List.copyOf(assignments.values());
  }

  @Override
  public synchronized void putAssignment(ModelAssignment a, boolean pending) {
    if (!providers.containsKey(a.providerId())) {
      throw new IllegalArgumentException("unknown provider: " + a.providerId());
    }
    assignments.put(key(a.slot(), a.role(), pending), new StoredAssignment(a, pending));
  }

  @Override
  public synchronized void removeAssignment(Slot slot, SlotRole role, boolean pending) {
    assignments.remove(key(slot, role, pending));
  }

  @Override
  public synchronized boolean promotePending() {
    List<StoredAssignment> pending = assignments.values().stream().filter(StoredAssignment::pending).toList();
    if (pending.isEmpty()) {
      return false;
    }
    for (StoredAssignment row : new ArrayList<>(pending)) {
      ModelAssignment a = row.assignment();
      assignments.remove(key(a.slot(), a.role(), true));
      assignments.put(key(a.slot(), a.role(), false), new StoredAssignment(a, false));
    }
    return true;
  }

  @Override
  public synchronized void seed(ProviderConnection provider, List<ModelAssignment> primaries) {
    insertProvider(provider);
    for (ModelAssignment a : primaries) {
      putAssignment(a, false);
    }
  }

  private static String key(Slot slot, SlotRole role, boolean pending) {
    return slot.wire() + "/" + role.wire() + "/" + (pending ? "pending" : "running");
  }
}
