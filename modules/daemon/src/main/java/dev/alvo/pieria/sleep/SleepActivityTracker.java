package dev.alvo.pieria.sleep;

import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * When the daemon last did work for a user. The scheduler sleeps only after a quiet spell, and a
 * running automatic sleep stops at its next chunk boundary once this moves past the run's start.
 */
@Component
public class SleepActivityTracker {
  private volatile Instant lastActivity = Instant.now();

  /** Record activity now. */
  public void touch() {
    lastActivity = Instant.now();
  }

  /** The latest recorded activity; the construction time until the first {@link #touch}. */
  public Instant lastActivity() {
    return lastActivity;
  }
}
