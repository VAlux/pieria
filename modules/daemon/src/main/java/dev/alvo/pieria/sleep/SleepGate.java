package dev.alvo.pieria.sleep;

import dev.alvo.pieria.config.SleepProperties;

import java.time.Duration;
import java.time.Instant;

/** The pure rules that decide whether a profile is due for an automatic sleep and whether the daemon is idle. */
public final class SleepGate {
  public static final String AUTO_OFF = "auto-off";
  public static final String RUNNING = "running";
  public static final String NOT_DUE_INTERVAL = "not-due-interval";
  public static final String BELOW_MIN_NEW = "below-min-new";

  /** {@code reason} is null when due, else the first rule that held the profile back. */
  public record Due(boolean due, String reason) {
  }

  private SleepGate() {
  }

  /**
   * Whether a profile should sleep now, ignoring daemon idleness. The reasons are checked in this
   * order: auto off, a sleep already running, the minimum interval since the last completed sleep
   * (null when there has been none), too few never-slept memories that cost a model call.
   */
  public static Due due(SleepProperties settings, Instant now, Instant lastCompleted, long neverSleptCounted,
                        boolean running) {
    if (!settings.auto()) {
      return new Due(false, AUTO_OFF);
    }
    if (running) {
      return new Due(false, RUNNING);
    }
    if (lastCompleted != null && now.isBefore(lastCompleted.plus(Duration.ofHours(settings.minIntervalHours())))) {
      return new Due(false, NOT_DUE_INTERVAL);
    }
    if (neverSleptCounted < settings.minNewMemories()) {
      return new Due(false, BELOW_MIN_NEW);
    }
    return new Due(true, null);
  }

  /** Whether the daemon has been quiet for {@code idleMinutes} with no other background work running. */
  public static boolean idle(Instant now, Instant lastActivity, int idleMinutes, boolean otherWorkRunning) {
    return !otherWorkRunning && !now.isBefore(lastActivity.plus(Duration.ofMinutes(idleMinutes)));
  }
}
