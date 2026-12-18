package dev.alvo.pieria.storage;

/**
 * The one rule for which memories may feed clusters and the wiki: the person's own, and those from an
 * outside source that is switched on. A memory whose source row is gone is not eligible.
 */
public final class SynthesisEligibility {

  private SynthesisEligibility() {
  }

  /** SQL predicate over the memories table aliased {@code a}; the alias must not be {@code s}. */
  public static String origin(String a) {
    return "(" + a + ".origin_source_id IS NULL OR " + a + ".origin_source_id IN ("
      + "SELECT source_id FROM synthesis_sources s WHERE s.profile_id = " + a + ".profile_id))";
  }
}
