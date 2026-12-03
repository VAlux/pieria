package dev.alvo.pieria.importance;

import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.config.toml.ConfigCodec;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Hash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The notes on what matters that a space's memories are judged against: the space's own, then its
 * ancestors' nearest first, then the global one.
 */
@Component
public class PrioritiesChain {

  private static final Logger log = LoggerFactory.getLogger(PrioritiesChain.class);

  private final MemoryStore store;
  private final EffectiveConfigResolver resolver;

  public PrioritiesChain(MemoryStore store, EffectiveConfigResolver resolver) {
    this.store = store;
    this.resolver = resolver;
  }

  /** The notes for {@code profileId}, most specific first, without blank or repeated ones. */
  public List<String> forProfile(String profileId) {
    Set<String> chain = new LinkedHashSet<>();
    List<String> owners = new ArrayList<>();
    owners.add(profileId);
    owners.addAll(store.profileAncestors(profileId));
    for (String owner : owners) {
      add(chain, storedNote(owner));
    }
    add(chain, resolver.global().importance().priorities());
    return List.copyOf(chain);
  }

  /** Identifies which notes a judgement saw; null when there were none. */
  public static String hash(List<String> chain) {
    if (chain.isEmpty()) {
      return null;
    }
    return Hash.sha256Hex(String.join("\n\n", chain).getBytes(StandardCharsets.UTF_8));
  }

  private static void add(Set<String> chain, String note) {
    if (note != null && !note.isBlank()) {
      chain.add(note.strip());
    }
  }

  /** The note in a profile's stored overrides; a row that cannot be read counts as no note. */
  private String storedNote(String profileId) {
    try {
      return store.getProfileConfig(profileId)
        .map(json -> ConfigCodec.bind(ConfigCodec.parseJson(json), DaemonOverrides.class))
        .map(DaemonOverrides::importance)
        .map(DaemonOverrides.Importance::priorities)
        .orElse(null);
    } catch (RuntimeException e) {
      log.warn("could not read stored priorities for {} ({}); treating as none", profileId, e.toString());
      return null;
    }
  }
}
