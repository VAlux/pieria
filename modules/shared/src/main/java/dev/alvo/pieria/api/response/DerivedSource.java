package dev.alvo.pieria.api.response;

/**
 * An outside source a derived memory (a cluster synthesis) rests on. The synthesis carries the
 * untrusted label of every source among its inputs, so outside text never loses its label by being
 * summarised.
 *
 * @param sourceId  the source's id: a harvest source id, or {@code doc-<16 hex>} for an outside document
 * @param harvester the harvester type, e.g. {@code "jira"} or {@code "document"}
 * @param trust     trust level; currently always {@link MemoryOrigin#UNTRUSTED}
 */
public record DerivedSource(String sourceId, String harvester, String trust) {

  /** {@link MemoryOrigin#SOURCE_ID_REGEX} already caps a valid id at 64 characters. */
  private static final int MAX_SOURCE_ID_CHARS = 64;

  /** One bounded line, cleaned like {@link MemoryOrigin#renderLabel()}: trust · harvester · source. */
  public String renderLabel() {
    return MemoryOrigin.clean(trust == null ? MemoryOrigin.UNTRUSTED : trust, MemoryOrigin.MAX_TRUST_CHARS)
      + " · " + MemoryOrigin.clean(harvester, MemoryOrigin.MAX_HARVESTER_CHARS)
      + " · " + MemoryOrigin.clean(sourceId, MAX_SOURCE_ID_CHARS);
  }
}
