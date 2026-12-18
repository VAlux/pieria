package dev.alvo.pieria.provenance;

import java.util.ArrayList;
import java.util.List;

/** Remembers each flip it is told about, as {@code profileId/sourceId/on}. */
public class RecordingSwitchListener implements SourceSwitchListener {
  public final List<String> flips = new ArrayList<>();

  @Override
  public void switched(String profileId, String sourceId, boolean on) {
    flips.add(profileId + "/" + sourceId + "/" + on);
  }
}
