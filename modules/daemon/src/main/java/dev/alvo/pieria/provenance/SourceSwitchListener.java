package dev.alvo.pieria.provenance;

/** Told when a source's switch for clusters and the wiki flips, so what was built from it can follow. */
public interface SourceSwitchListener {

  /**
   * @param profileId the owning profile's id
   * @param sourceId  a harvest source's id, or a document's source id
   * @param on        the new value of the switch
   */
  void switched(String profileId, String sourceId, boolean on);
}
