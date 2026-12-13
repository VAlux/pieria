package dev.alvo.pieria.model.slots;

import java.util.Locale;

public enum SlotRole {
  PRIMARY, FALLBACK;

  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static SlotRole fromWire(String value) {
    if (value != null) {
      String normalized = value.strip().toLowerCase(Locale.ROOT);
      for (SlotRole candidate : values()) {
        if (candidate.wire().equals(normalized)) {
          return candidate;
        }
      }
    }
    throw new IllegalArgumentException("unknown SlotRole: " + value);
  }
}
