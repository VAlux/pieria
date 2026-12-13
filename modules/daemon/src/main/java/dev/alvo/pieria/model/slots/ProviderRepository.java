package dev.alvo.pieria.model.slots;

import java.util.List;
import java.util.Optional;

/** Persistence of saved providers and slot assignments. */
public interface ProviderRepository {

  boolean hasProviders();

  List<ProviderConnection> providers();

  Optional<ProviderConnection> provider(String id);

  /** Inserts the provider, generating an id when {@code p.id()} is null. */
  ProviderConnection insertProvider(ProviderConnection p);

  ProviderConnection updateProvider(ProviderConnection p);

  /**
   * Deletes the provider.
   *
   * @throws IllegalStateException when any slot assignment (running or pending) still references it
   */
  void deleteProvider(String id);

  List<StoredAssignment> assignments();

  void putAssignment(ModelAssignment a, boolean pending);

  void removeAssignment(Slot slot, SlotRole role, boolean pending);

  /** Moves pending rows to running in one transaction; true when any moved. */
  boolean promotePending();

  /** Inserts the provider and the running primaries in one transaction. */
  void seed(ProviderConnection provider, List<ModelAssignment> primaries);
}
