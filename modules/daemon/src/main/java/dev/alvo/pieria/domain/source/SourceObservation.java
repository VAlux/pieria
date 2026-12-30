package dev.alvo.pieria.domain.source;

import dev.alvo.pieria.tools.Hash;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * One completely read version of an outside item.
 *
 * @param lifetime  the item's ingest session, new for an item that was deleted and returned
 * @param raw       only stored as text, so nothing was extracted
 * @param digest    of the whole item, whatever order its parts came in
 * @param fragments digests of the parts that keep their name between versions; empty when there are none
 * @param produced  the memories this version's extraction stored
 */
public record SourceObservation(String profileId, String sourceId, String item, String lifetime, boolean raw, String digest,
                                Map<String, String> fragments, Set<String> produced) {

  public record Part(String name, String digest) {
  }

  /** A name used twice identifies nothing, so those parts count only towards the whole. */
  public static SourceObservation of(String profileId, String sourceId, String item, String lifetime, boolean raw,
                                     List<Part> parts, Set<String> produced) {
    Map<String, String> named = new TreeMap<>();
    Set<String> twice = new HashSet<>();
    List<String> all = new ArrayList<>();
    for (Part part : parts) {
      all.add(Hash.hash128(part.name == null ? "" : part.name, part.digest));
      if (part.name != null && !part.name.isBlank() && named.put(part.name, part.digest) != null) {
        twice.add(part.name);
      }
    }
    named.keySet().removeAll(twice);
    Collections.sort(all);
    return new SourceObservation(profileId, sourceId, item, lifetime, raw, Hash.hash128(all.toArray(String[]::new)),
      raw ? Map.of() : named, produced);
  }
}
