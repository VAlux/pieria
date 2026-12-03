package dev.alvo.pieria.domain.importance;

import java.util.Locale;

/** How much a memory matters to the person, as judged by the model or a rule or set by the person. */
public enum Importance {
  HIGH, NORMAL, LOW;

  /** The lowercase value used in storage and on the wire. */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Parses a wire value, ignoring case; {@link IllegalArgumentException} when it is unknown. */
  public static Importance fromWire(String wire) {
    if (wire == null) {
      throw new IllegalArgumentException("Unknown Importance: null");
    }
    try {
      return valueOf(wire.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unknown Importance: " + wire, e);
    }
  }
}
