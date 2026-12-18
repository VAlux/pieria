package dev.alvo.pieria.provenance;

import org.springframework.stereotype.Component;

/** Placeholder until the provenance work reacts to a flip. */
@Component
class NoopSourceSwitchListener implements SourceSwitchListener {

  @Override
  public void switched(String profileId, String sourceId, boolean on) {
    // Nothing is derived from the switch yet.
  }
}
