package dev.alvo.pieria.documents.read.support;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;

/** Document metadata dates: ISO date-times and dates, the way OpenDocument and EPUB write them. */
public final class DocumentDates {

  private DocumentDates() {}

  /** A date-time (no offset means UTC) or a plain date (start of day UTC); null if neither. */
  public static Instant parse(String value) {
    if (value == null) {
      return null;
    }
    String text = value.strip();
    try {
      TemporalAccessor parsed =
          DateTimeFormatter.ISO_DATE_TIME.parseBest(
              text, OffsetDateTime::from, LocalDateTime::from);
      return parsed instanceof OffsetDateTime offset
          ? offset.toInstant()
          : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC);
    } catch (DateTimeParseException notDateTime) {
      try {
        return LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC);
      } catch (DateTimeParseException notDate) {
        return null;
      }
    }
  }
}
