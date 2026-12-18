package dev.alvo.pieria.provenance;

import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Component;

/** Carries a source's flip into the clusters: what rests on it is dirtied, and when it turns on, rediscovered. */
@Component
public class ClusterSourceSwitch implements SourceSwitchListener {

  private final MemoryStore store;

  public ClusterSourceSwitch(MemoryStore store) {
    this.store = store;
  }

  @Override
  public void switched(String profileId, String sourceId, boolean on) {
    store.writeClusters(repo -> {
      repo.sourceSwitched(profileId, sourceId, on);
      return null;
    });
  }
}
