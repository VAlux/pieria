package dev.alvo.pieria.model.slots;

import java.util.Locale;

public enum ProviderDialect {
  OPENAI, AZURE;

  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  public static ProviderDialect fromWire(String value) {
    if (value != null) {
      String normalized = value.strip().toLowerCase(Locale.ROOT);
      for (ProviderDialect candidate : values()) {
        if (candidate.wire().equals(normalized)) {
          return candidate;
        }
      }
    }
    throw new IllegalArgumentException("unknown ProviderDialect: " + value);
  }
}
