package dev.alvo.pieria.importance;

import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.importance.RuleAssessments;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Comparator;
import java.util.Locale;
import java.util.Objects;

/**
 * Places a memory into one of the four Eisenhower groups of the "Now" view. A pure function of the
 * stored importance and date anchor (the model's assessment, overridden by the person's
 * corrections), the moment asked about and the zone, so it is computed on every read and never
 * stored. All day arithmetic is done here, in Java.
 */
public final class Urgency {

  public static final int IMPORTANT_AND_URGENT = 1;
  public static final int IMPORTANT_NOT_URGENT = 2;
  public static final int URGENT_NOT_IMPORTANT = 3;
  public static final int NEITHER = 4;

  private static final String MODEL = "model";
  private static final String RULE = RuleAssessments.CLASSIFIER;
  private static final String PERSON = "person";

  private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH);
  private static final DateTimeFormatter DAY_MONTH = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH);
  private static final DateTimeFormatter DAY_MONTH_YEAR = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);
  private static final DateTimeFormatter MONTH_YEAR = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

  // Pinned first; then by days ascending, which puts the most overdue first and the soonest next; then
  // HIGH before NORMAL before LOW; then by id.
  private static final Comparator<Ranked> URGENT_ORDER = pinnedFirst()
    .thenComparing(r -> r.placement().days(), Comparator.nullsLast(Comparator.naturalOrder()))
    .thenComparing(r -> r.effective().importance())
    .thenComparing(Ranked::memoryId);

  // Pinned first; then what is coming up (days >= 0) by days ascending; then HIGH before NORMAL before LOW;
  // then newest first; then by id.
  private static final Comparator<Ranked> NOT_URGENT_ORDER = pinnedFirst()
    .thenComparing(r -> isUpcoming(r) ? 0 : 1)
    .thenComparing(r -> isUpcoming(r) ? r.placement().days() : 0)
    .thenComparing(r -> r.effective().importance())
    .thenComparing(Ranked::statedAt, Comparator.nullsLast(Comparator.reverseOrder()))
    .thenComparing(Ranked::memoryId);

  private Urgency() {
  }

  /** How near a date must be to count as urgent, in days. */
  public record Thresholds(int deadlineDays, int scheduledDays, int overdueDays) {

    public static Thresholds of(ImportanceProperties p) {
      return new Thresholds(p.deadlineDays(), p.scheduledDays(), p.overdueDays());
    }
  }

  /**
   * The importance and anchor in force once the person's corrections are applied.
   *
   * @param importanceSetBy who set the importance: {@code model}, {@code rule} or {@code person}
   * @param anchorSetBy     who set the anchor: {@code model}, {@code rule} or {@code person}
   */
  public record Effective(Importance importance, String importanceSetBy, Anchor anchor, String anchorSetBy,
                          boolean pinned, Instant dismissedAt) {
  }

  /**
   * Where a memory lands.
   *
   * @param days  the anchor's reference day minus today in the zone, 0 while a scheduled period is in
   *              progress; null when there is no resolved anchor
   * @param label the short phrase shown next to the memory; null when it has no date
   */
  public record Placement(int group, boolean important, boolean urgent, Integer days, String label) {
  }

  /** A placed memory with what ordering needs. */
  public record Ranked(String memoryId, Effective effective, Placement placement, Instant statedAt) {
  }

  /** The assessment with every field the person set replacing the model's; the assessment must be non-null. */
  public static Effective effective(Assessment assessment, Attention attention) {
    Objects.requireNonNull(assessment, "assessment");
    var assessedBy = RULE.equals(assessment.classifier()) ? RULE : MODEL;

    var importance = assessment.importance();
    var importanceSetBy = assessedBy;
    var anchor = assessment.anchor();
    var anchorSetBy = assessedBy;
    var pinned = false;
    Instant dismissedAt = null;

    if (attention != null) {
      if (attention.importance() != null) {
        importance = attention.importance();
        importanceSetBy = PERSON;
      }
      if (attention.anchorKind() != null) {
        anchor = attention.anchorKind() == AnchorKind.NONE
          ? Anchor.NONE
          : new Anchor(attention.anchorKind(), AnchorStatus.RESOLVED, attention.anchorValue(),
            attention.anchorPrecision(), null);
        anchorSetBy = PERSON;
      }
      pinned = attention.pinned();
      dismissedAt = attention.dismissedAt();
    }
    return new Effective(importance, importanceSetBy, anchor, anchorSetBy, pinned, dismissedAt);
  }

  /** Places one memory as of {@code at}, reading dates in {@code zone}. */
  public static Placement place(Effective e, Instant at, ZoneId zone, Thresholds t) {
    var anchor = e.anchor();
    var important = e.importance() == Importance.HIGH;
    if (anchor == null || anchor.kind() == AnchorKind.NONE || anchor.status() == null
      || anchor.status() == AnchorStatus.NONE) {
      return placement(important, false, null, null);
    }
    var deadline = anchor.kind() == AnchorKind.DEADLINE;
    var reference = anchor.status() == AnchorStatus.RESOLVED ? reference(anchor, zone, deadline) : null;
    if (reference == null) {
      return placement(important, false, null, "date unclear");
    }
    var today = at.atZone(zone).toLocalDate();
    int days = (int) ChronoUnit.DAYS.between(today, reference.day());
    return deadline
      ? deadlinePlacement(important, days, anchor, reference, today, t)
      : scheduledPlacement(important, days, anchor, reference, today, t);
  }

  /** The comparator for one group's rows; groups 1 and 3 are the urgent ones. */
  public static Comparator<Ranked> order(int group) {
    return switch (group) {
      case IMPORTANT_AND_URGENT, URGENT_NOT_IMPORTANT -> URGENT_ORDER;
      case IMPORTANT_NOT_URGENT, NEITHER -> NOT_URGENT_ORDER;
      default -> throw new IllegalArgumentException("Unknown group: " + group);
    };
  }

  private static Comparator<Ranked> pinnedFirst() {
    return Comparator.comparing(r -> !r.effective().pinned());
  }

  private static boolean isUpcoming(Ranked r) {
    var days = r.placement().days();
    return days != null && days >= 0;
  }

  private static Placement deadlinePlacement(boolean important, int days, Anchor anchor, Reference reference,
                                             LocalDate today, Thresholds t) {
    if (days < -t.overdueDays()) {
      return placement(important, false, days, "past deadline");
    }
    if (days <= t.deadlineDays()) {
      var label = days < 0
        ? "overdue by " + plural(-days)
        : days == 0 ? "due today" : days == 1 ? "due tomorrow" : "due in " + days + " days";
      return placement(important, true, days, label);
    }
    var period = periodLabel(anchor.precision(), reference.start(), today);
    return placement(important, false, days, period == null ? "due in " + days + " days" : "due " + period);
  }

  private static Placement scheduledPlacement(boolean important, int days, Anchor anchor, Reference reference,
                                              LocalDate today, Thresholds t) {
    if (isPeriod(anchor.precision())) {
      return scheduledPeriodPlacement(important, days, anchor.precision(), reference.start(), today, t);
    }
    if (days < 0) {
      return placement(important, false, days, "past");
    }
    if (days <= t.scheduledDays()) {
      var label = days == 0
        ? (reference.time() == null ? "today" : "today " + reference.time().format(TIME))
        : days == 1 ? "tomorrow" : "in " + days + " days";
      return placement(important, true, days, label);
    }
    var period = periodLabel(anchor.precision(), reference.start(), today);
    return placement(important, false, days, period == null ? "in " + days + " days" : period);
  }

  /**
   * A scheduled week, weekend, month or year. Before it starts it is named by its period, urgent
   * within {@code scheduledDays} of its first day; from its first day to its last it is in progress
   * ({@code days} 0), urgent for a week or a weekend but not for a month or a year; after its last
   * day it is past.
   */
  private static Placement scheduledPeriodPlacement(boolean important, int days, AnchorPrecision precision,
                                                    LocalDate start, LocalDate today, Thresholds t) {
    if (today.isBefore(start)) {
      return placement(important, days <= t.scheduledDays(), days, periodLabel(precision, start, today));
    }
    if (!today.isAfter(periodEnd(start, precision))) {
      var shortPeriod = precision == AnchorPrecision.WEEK || precision == AnchorPrecision.WEEKEND;
      return placement(important, shortPeriod, 0, currentPeriodLabel(precision));
    }
    return placement(important, false, days, "past");
  }

  private static boolean isPeriod(AnchorPrecision precision) {
    return precision == AnchorPrecision.WEEK || precision == AnchorPrecision.WEEKEND
      || precision == AnchorPrecision.MONTH || precision == AnchorPrecision.YEAR;
  }

  /** How a period in progress is named. */
  private static String currentPeriodLabel(AnchorPrecision precision) {
    return switch (precision) {
      case WEEK -> "this week";
      case WEEKEND -> "this weekend";
      case MONTH -> "this month";
      case YEAR -> "this year";
      case DATETIME, DAY -> throw new IllegalArgumentException("Not a period: " + precision);
    };
  }

  /** How a period is named before it starts; null for a day or a moment, which say "in N days". */
  private static String periodLabel(AnchorPrecision precision, LocalDate start, LocalDate today) {
    if (precision == null) {
      return null;
    }
    return switch (precision) {
      case WEEK -> "the week of " + dayMonth(start, today);
      case WEEKEND -> "the weekend of " + dayMonth(start, today);
      case MONTH -> "in " + start.format(MONTH_YEAR);
      case YEAR -> "in " + start.getYear();
      case DATETIME, DAY -> null;
    };
  }

  private static String dayMonth(LocalDate date, LocalDate today) {
    return date.getYear() == today.getYear() ? date.format(DAY_MONTH) : date.format(DAY_MONTH_YEAR);
  }

  private static String plural(int days) {
    return days == 1 ? "1 day" : days + " days";
  }

  private static Placement placement(boolean important, boolean urgent, Integer days, String label) {
    var group = important
      ? (urgent ? IMPORTANT_AND_URGENT : IMPORTANT_NOT_URGENT)
      : (urgent ? URGENT_NOT_IMPORTANT : NEITHER);
    return new Placement(group, important, urgent, days, label);
  }

  /**
   * The day an anchor counts as ({@code day}: the last day of its period for a deadline, the first
   * for a scheduled item), where its period starts, and for a moment the time of day in the zone.
   */
  private record Reference(LocalDate day, LocalDate start, LocalTime time) {
  }

  /** The reference of a resolved anchor; null when its value cannot be read, which reads as unclear. */
  private static Reference reference(Anchor anchor, ZoneId zone, boolean deadline) {
    var value = anchor.value();
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      LocalDate start;
      LocalTime time = null;
      if (value.indexOf('T') >= 0) {
        var local = OffsetDateTime.parse(value).atZoneSameInstant(zone).toLocalDateTime();
        start = local.toLocalDate();
        time = anchor.precision() == AnchorPrecision.DATETIME ? local.toLocalTime() : null;
      } else {
        start = LocalDate.parse(value);
      }
      return new Reference(deadline ? periodEnd(start, anchor.precision()) : start, start, time);
    } catch (DateTimeException e) {
      return null;
    }
  }

  private static LocalDate periodEnd(LocalDate start, AnchorPrecision precision) {
    if (precision == null) {
      return start;
    }
    return switch (precision) {
      case WEEK -> start.plusDays(6);
      case WEEKEND -> start.plusDays(1);
      case MONTH -> start.with(TemporalAdjusters.lastDayOfMonth());
      case YEAR -> start.with(TemporalAdjusters.lastDayOfYear());
      case DATETIME, DAY -> start;
    };
  }
}
