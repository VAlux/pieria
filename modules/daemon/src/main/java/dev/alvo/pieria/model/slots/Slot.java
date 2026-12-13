package dev.alvo.pieria.model.slots;

import java.util.Locale;

public enum Slot {
  SMALL, BIG, EMBEDDING;

  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static Slot fromWire(String value) {
    if (value != null) {
      String normalized = value.strip().toLowerCase(Locale.ROOT);
      for (Slot candidate : values()) {
        if (candidate.wire().equals(normalized)) {
          return candidate;
        }
      }
    }
    throw new IllegalArgumentException("unknown Slot: " + value);
  }
}
