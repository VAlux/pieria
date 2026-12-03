package dev.alvo.pieria.tools;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Deterministic resolution of a date phrase quoted from a conversation into calendar days.
 *
 * <p>Two entry points share one grammar. {@link #resolveStrict} accepts exactly the forms ingestion
 * has always honoured when it grounds an effective phrase, so ingest does not start resolving more
 * than it did. {@link #resolve} adds the forms a model is likely to quote verbatim: written dates, a
 * lowercase month and a bare year. Hedged phrases ("around", "maybe") and references with no calendar
 * definition ({@link RelativeDates#FUZZY}) are never resolved by either.
 */
public final class DatePhrases {

  /** How precisely the phrase pinned the date down. */
  public enum Precision { DATETIME, DAY, WEEK, WEEKEND, MONTH, YEAR }

  /**
   * A resolved phrase. {@code start..end} are inclusive calendar days; {@code dateTime} is non-null only
   * for {@link Precision#DATETIME}, where {@code start == end == dateTime.toLocalDate()}.
   */
  public record Resolved(LocalDate start, LocalDate end, OffsetDateTime dateTime, Precision precision) {
    private static Resolved day(LocalDate date) {
      return new Resolved(date, date, null, Precision.DAY);
    }
  }

  private static final Pattern HEDGE = Pattern.compile(".*(sometime|some time|around|approximately|maybe).*");
  private static final Pattern ORDINAL = Pattern.compile("(\\d+)(?:st|nd|rd|th)\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern YEAR = Pattern.compile("\\d{4}");

  private static final DateTimeFormatter STRICT_MONTH_YEAR =
    DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);
  private static final DateTimeFormatter LENIENT_MONTH_YEAR = insensitive("MMMM uuuu");
  private static final List<DateTimeFormatter> WRITTEN_DATES = List.of(
    insensitive("d MMMM uuuu"), insensitive("d MMM uuuu"),
    insensitive("MMMM d, uuuu"), insensitive("MMMM d uuuu"),
    insensitive("MMM d, uuuu"), insensitive("MMM d uuuu"));

  private DatePhrases() {
  }

  /**
   * Only the forms ingestion resolves today: an ISO offset date-time or date, {@code yesterday},
   * {@code today}, {@code tomorrow} and {@link RelativeDates#PERIOD} (both need {@code spokenOn}),
   * {@code MMMM yyyy} (case-sensitive), {@code the week of <ISO date>} and
   * {@code the weekend of <ISO date>}.
   *
   * @return the resolution, or {@code null} when the phrase is none of these or is hedged or fuzzy
   */
  public static Resolved resolveStrict(String phrase, LocalDate spokenOn) {
    return resolve(phrase, spokenOn, false);
  }

  /**
   * {@link #resolveStrict} plus written dates ({@code 15 March 2026}, {@code 15th March 2026},
   * {@code March 15, 2026}, {@code 15 Mar 2026}, month names case-insensitive), a lowercase
   * {@code june 2026} and a bare year such as {@code 2027}.
   *
   * @return the resolution, or {@code null} when the phrase is unknown, hedged or fuzzy
   */
  public static Resolved resolve(String phrase, LocalDate spokenOn) {
    return resolve(phrase, spokenOn, true);
  }

  private static Resolved resolve(String phrase, LocalDate spokenOn, boolean extended) {
    if (phrase == null) return null;
    String text = phrase.trim();
    if (HEDGE.matcher(text.toLowerCase(Locale.ROOT)).matches() || RelativeDates.FUZZY.matcher(text).find()) return null;
    try {
      OffsetDateTime dateTime = OffsetDateTime.parse(text);
      LocalDate date = dateTime.toLocalDate();
      return new Resolved(date, date, dateTime, Precision.DATETIME);
    } catch (RuntimeException ignored) {
    }
    try {
      return Resolved.day(LocalDate.parse(text));
    } catch (RuntimeException ignored) {
    }
    if (spokenOn != null) {
      int days = switch (text.toLowerCase(Locale.ROOT)) {
        case "yesterday" -> -1;
        case "today" -> 0;
        case "tomorrow" -> 1;
        default -> Integer.MIN_VALUE;
      };
      if (days != Integer.MIN_VALUE) return Resolved.day(spokenOn.plusDays(days));
      var relative = RelativeDates.PERIOD.matcher(text);
      if (relative.matches()) text = RelativeDates.period(relative.group(1), relative.group(2), spokenOn);
    }
    Resolved month = month(text, STRICT_MONTH_YEAR);
    if (month != null) return month;
    if (text.startsWith("the week of ") || text.startsWith("the weekend of ")) {
      boolean week = text.startsWith("the week of ");
      try {
        LocalDate start = LocalDate.parse(text.substring(text.lastIndexOf(' ') + 1));
        return week ? new Resolved(start, start.plusDays(6), null, Precision.WEEK)
          : new Resolved(start, start.plusDays(1), null, Precision.WEEKEND);
      } catch (RuntimeException ignored) {
      }
    }
    return extended ? extended(text) : null;
  }

  private static Resolved extended(String text) {
    String unordinal = ORDINAL.matcher(text).replaceAll("$1");
    for (DateTimeFormatter format : WRITTEN_DATES) {
      try {
        return Resolved.day(LocalDate.parse(unordinal, format));
      } catch (RuntimeException ignored) {
      }
    }
    Resolved month = month(text, LENIENT_MONTH_YEAR);
    if (month != null) return month;
    if (YEAR.matcher(text).matches()) {
      Year year = Year.of(Integer.parseInt(text));
      return new Resolved(year.atDay(1), year.atMonth(12).atEndOfMonth(), null, Precision.YEAR);
    }
    return null;
  }

  private static Resolved month(String text, DateTimeFormatter format) {
    try {
      YearMonth month = YearMonth.parse(text, format);
      return new Resolved(month.atDay(1), month.atEndOfMonth(), null, Precision.MONTH);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static DateTimeFormatter insensitive(String pattern) {
    return new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern)
      .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT);
  }
}
