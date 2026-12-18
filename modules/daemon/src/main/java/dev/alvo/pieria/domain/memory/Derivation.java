package dev.alvo.pieria.domain.memory;

import java.util.Set;

/**
 * What a derived memory (a cluster synthesis) was built from: the outside sources behind it, and
 * whether any of its inputs was the person's own. A memory without one is not derived and is judged
 * by its own origin.
 */
public record Derivation(Set<String> sources, boolean ownInputs) {

  public Derivation {
    sources = Set.copyOf(sources);
  }
}
