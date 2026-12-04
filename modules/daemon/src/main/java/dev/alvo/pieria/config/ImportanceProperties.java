package dev.alvo.pieria.config;

import dev.alvo.pieria.config.model.DaemonOverrides;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * Importance and urgency tuning for the "Now" view: how soon a dated item counts as urgent, the
 * free-text note that tells the model what matters, and the background worker that judges
 * importance.
 *
 * <p>{@code priorities}, the three day counts and {@code zone} are per-profile tunable (see
 * {@link DaemonOverrides.Importance}); the worker settings are process-global and deliberately
 * absent from the overrides. The worker shares {@code pieria.model.max-concurrent-structured-calls}
 * with every other structured model call.
 *
 * @param priorities       what matters to the user in this space, in their own words (at most
 *                         {@link #MAX_PRIORITIES_CHARS} characters; blank when unset)
 * @param deadlineDays     days before a deadline at which an item becomes urgent
 * @param scheduledDays    days before a scheduled item at which it becomes urgent
 * @param overdueDays      days an overdue item stays urgent
 * @param zone             time zone dates are read in; blank means the system zone
 * @param batchSize        memories judged per worker pass
 * @param maxAttempts      attempts before a memory is given up on
 * @param pollMs           worker poll interval
 * @param schedulerEnabled whether the background worker runs at all
 */
@ConfigurationProperties(prefix = "pieria.importance")
public record ImportanceProperties(
  @DefaultValue("") String priorities,
  @DefaultValue("3") int deadlineDays,
  @DefaultValue("2") int scheduledDays,
  @DefaultValue("7") int overdueDays,
  @DefaultValue("") String zone,
  @DefaultValue("20") int batchSize,
  @DefaultValue("3") int maxAttempts,
  @DefaultValue("5000") long pollMs,
  @DefaultValue("true") boolean schedulerEnabled) {

  private static final Logger log = LoggerFactory.getLogger(ImportanceProperties.class);

  public static final int MAX_PRIORITIES_CHARS = 2000;

  public static final ImportanceProperties DEFAULT =
    new ImportanceProperties("", 3, 2, 7, "", 20, 3, 5000L, true);

  /**
   * Never throws: these are bound from {@code pieria.properties} at startup, and a bad value there
   * must not stop the daemon. An unknown zone falls back to the system zone and an overlong note is
   * cut to {@link #MAX_PRIORITIES_CHARS}, each with a warning; the global config surface and
   * {@link #overlay} reject both before they are saved.
   */
  public ImportanceProperties {
    priorities = priorities == null ? "" : priorities.strip();
    if (!prioritiesFit(priorities)) {
      log.warn("pieria.importance.priorities is longer than {} characters; using its first {}",
        MAX_PRIORITIES_CHARS, MAX_PRIORITIES_CHARS);
      int end = Character.isHighSurrogate(priorities.charAt(MAX_PRIORITIES_CHARS - 1))
        ? MAX_PRIORITIES_CHARS - 1 : MAX_PRIORITIES_CHARS;
      priorities = priorities.substring(0, end);
    }
    zone = zone == null ? "" : zone.strip();
    if (!knownZone(zone)) {
      log.warn("pieria.importance.zone '{}' is not a known time zone; using the system zone", zone);
      zone = "";
    }
    deadlineDays = Math.max(0, deadlineDays);
    scheduledDays = Math.max(0, scheduledDays);
    overdueDays = Math.max(0, overdueDays);
    batchSize = Math.max(1, batchSize);
    maxAttempts = Math.max(1, maxAttempts);
    pollMs = Math.max(1, pollMs);
  }

  /** Whether {@code zone} is blank (the system zone) or names a time zone Java knows. */
  public static boolean knownZone(String zone) {
    if (zone == null || zone.isBlank()) {
      return true;
    }
    try {
      ZoneId.of(zone.strip());
      return true;
    } catch (DateTimeException e) {
      return false;
    }
  }

  /** Whether a priorities note fits in {@link #MAX_PRIORITIES_CHARS}, measured as stored: stripped. */
  public static boolean prioritiesFit(String priorities) {
    return priorities == null || priorities.strip().length() <= MAX_PRIORITIES_CHARS;
  }

  /**
   * @param key how the setting is named in the message
   * @throws IllegalArgumentException when {@code zone} is not {@link #knownZone known}
   */
  public static void requireKnownZone(String key, String zone) {
    if (!knownZone(zone)) {
      throw new IllegalArgumentException(key + " is not a known time zone: " + zone.strip());
    }
  }

  /**
   * @param key how the setting is named in the message
   * @throws IllegalArgumentException when {@code priorities} does not {@link #prioritiesFit fit}
   */
  public static void requirePrioritiesFit(String key, String priorities) {
    if (!prioritiesFit(priorities)) {
      throw new IllegalArgumentException(key + " must be at most " + MAX_PRIORITIES_CHARS + " characters");
    }
  }

  /** The zone dates are read in: the configured one, or the system zone when blank. */
  public ZoneId zoneId() {
    return zone.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(zone);
  }

  private static <T> T value(T override, T base) {
    return override == null ? base : override;
  }

  /**
   * These properties with every non-null override applied; a null field inherits.
   *
   * @throws IllegalArgumentException when the override's note is too long or its zone is unknown
   */
  public ImportanceProperties overlay(DaemonOverrides.Importance o) {
    if (o == null) {
      return this;
    }
    requirePrioritiesFit("importance.priorities", o.priorities());
    requireKnownZone("importance.zone", o.zone());
    return new ImportanceProperties(value(o.priorities(), priorities), value(o.deadlineDays(), deadlineDays),
      value(o.scheduledDays(), scheduledDays), value(o.overdueDays(), overdueDays), value(o.zone(), zone),
      batchSize, maxAttempts, pollMs, schedulerEnabled);
  }

  /** The per-profile tunable subset, fully populated. */
  public DaemonOverrides.Importance overrides() {
    return new DaemonOverrides.Importance(priorities, deadlineDays, scheduledDays, overdueDays, zone);
  }
}
