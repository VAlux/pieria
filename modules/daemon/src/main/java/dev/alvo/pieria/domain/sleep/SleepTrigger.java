package dev.alvo.pieria.domain.sleep;

/** What started a sleep run: the idle scheduler or an explicit request. */
public enum SleepTrigger {
  AUTO("auto"),
  MANUAL("manual");

  private final String wire;

  SleepTrigger(String wire) {
    this.wire = wire;
  }

  public String wire() {
    return wire;
  }

  public static SleepTrigger fromWire(String wire) {
    for (SleepTrigger trigger : values()) {
      if (trigger.wire.equals(wire)) {
        return trigger;
      }
    }
    throw new IllegalArgumentException("Unknown sleep trigger: " + wire);
  }
}
