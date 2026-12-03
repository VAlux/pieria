package dev.alvo.pieria.domain.importance;

import java.util.Locale;

/** Whether the date a memory mentions could be turned into a concrete one. */
public enum AnchorStatus {
  RESOLVED, UNRESOLVED, NONE;

  /** The lowercase value used in storage and on the wire. */
  public String wire() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Parses a wire value, ignoring case; {@link IllegalArgumentException} when it is unknown. */
  public static AnchorStatus fromWire(String wire) {
    if (wire == null) {
      throw new IllegalArgumentException("Unknown AnchorStatus: null");
    }
    try {
      return valueOf(wire.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Unknown AnchorStatus: " + wire, e);
    }
  }
}
