package dev.alvo.pieria.domain.importance;

import java.util.Locale;

/** What a date attached to a memory means: something due by it, something happening at it, or no date. */
public enum AnchorKind {
  DEADLINE, SCHEDULED, NONE;

  /** The lowercase value used in storage and on the wire. */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Parses a wire value, ignoring case; {@link IllegalArgumentException} when it is unknown. */
  public static AnchorKind fromWire(String wire) {
    if (wire == null) {
      throw new IllegalArgumentException("Unknown AnchorKind: null");
    }
    try {
      return valueOf(wire.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unknown AnchorKind: " + wire, e);
    }
  }
}
