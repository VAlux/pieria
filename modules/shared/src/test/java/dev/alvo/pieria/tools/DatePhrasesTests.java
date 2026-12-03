package dev.alvo.pieria.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DatePhrasesTests {
  static final LocalDate SPOKEN = LocalDate.parse("2026-12-03"); // a Thursday

  @Test void isoDateTimeKeepsItsTime() {
    var r = DatePhrases.resolve("2026-12-05T09:30:00+02:00", SPOKEN);
    assertThat(r.precision()).isEqualTo(DatePhrases.Precision.DATETIME);
    assertThat(r.dateTime()).isEqualTo(OffsetDateTime.parse("2026-12-05T09:30:00+02:00"));
    assertThat(r.start()).isEqualTo(LocalDate.parse("2026-12-05"));
    assertThat(r.end()).isEqualTo(LocalDate.parse("2026-12-05"));
  }

  @Test void relativeDaysNeedTheSpokenDate() {
    assertThat(DatePhrases.resolve("tomorrow", SPOKEN).start()).isEqualTo(LocalDate.parse("2026-12-04"));
    assertThat(DatePhrases.resolve("tomorrow", null)).isNull();
  }

  @Test void periodsKeepTheirGranularity() {
    var week = DatePhrases.resolve("next week", SPOKEN); // Mon 2026-12-07 .. Sun 2026-12-13
    assertThat(List.of(week.start(), week.end()))
      .containsExactly(LocalDate.parse("2026-12-07"), LocalDate.parse("2026-12-13"));
    assertThat(week.precision()).isEqualTo(DatePhrases.Precision.WEEK);
    var weekend = DatePhrases.resolve("the weekend of 2026-12-05", null);
    assertThat(List.of(weekend.start(), weekend.end()))
      .containsExactly(LocalDate.parse("2026-12-05"), LocalDate.parse("2026-12-06"));
    assertThat(weekend.precision()).isEqualTo(DatePhrases.Precision.WEEKEND);
    var month = DatePhrases.resolve("March 2027", null);
    assertThat(List.of(month.start(), month.end()))
      .containsExactly(LocalDate.parse("2027-03-01"), LocalDate.parse("2027-03-31"));
    assertThat(month.precision()).isEqualTo(DatePhrases.Precision.MONTH);
    var year = DatePhrases.resolve("2027", null);
    assertThat(List.of(year.start(), year.end(), year.precision()))
      .containsExactly(LocalDate.parse("2027-01-01"), LocalDate.parse("2027-12-31"), DatePhrases.Precision.YEAR);
  }

  @ParameterizedTest
  @ValueSource(strings = {"15 March 2026", "15th March 2026", "March 15, 2026", "march 15 2026", "15 Mar 2026", "Mar 15, 2026"})
  void writtenDatesResolveToADay(String phrase) {
    assertThat(DatePhrases.resolve(phrase, null)).isEqualTo(new DatePhrases.Resolved(
      LocalDate.parse("2026-03-15"), LocalDate.parse("2026-03-15"), null, DatePhrases.Precision.DAY));
  }

  @Test void impossibleWrittenDatesStayUnresolved() {
    assertThat(DatePhrases.resolve("30 February 2026", null)).isNull();
  }

  @Test void hedgedWrittenDatesStayUnresolved() {
    assertThat(DatePhrases.resolve("around 15 March 2026", null)).isNull();
  }

  @ParameterizedTest
  @ValueSource(strings = {"next summer", "recently", "soon", "sometime in May", "around 2026-12-05", "maybe tomorrow",
    "a while ago", "Friday", ""})
  void fuzzyAndUnknownPhrasesStayUnresolved(String phrase) {
    assertThat(DatePhrases.resolve(phrase, SPOKEN)).isNull();
  }

  @Test void strictRejectsTheExtendedForms() {
    assertThat(DatePhrases.resolveStrict("15 March 2026", null)).isNull();
    assertThat(DatePhrases.resolveStrict("2027", null)).isNull();
    assertThat(DatePhrases.resolveStrict("june 2026", null)).isNull(); // strict month names stay case-sensitive, as today
    assertThat(DatePhrases.resolveStrict("next year", SPOKEN)).isNull();
  }

  @Test void lowercaseMonthAndRelativeYearResolveWhenExtended() {
    assertThat(DatePhrases.resolve("june 2026", null).start()).isEqualTo(LocalDate.parse("2026-06-01"));
    assertThat(DatePhrases.resolve("next year", SPOKEN).precision()).isEqualTo(DatePhrases.Precision.YEAR);
  }

  @Test void strictKeepsTheFormsIngestAlreadyHandled() {
    assertThat(DatePhrases.resolveStrict("tomorrow", SPOKEN).start()).isEqualTo(LocalDate.parse("2026-12-04"));
    assertThat(DatePhrases.resolveStrict("March 2027", null).precision()).isEqualTo(DatePhrases.Precision.MONTH);
    assertThat(DatePhrases.resolveStrict("the week of 2026-12-07", null).end()).isEqualTo(LocalDate.parse("2026-12-13"));
    assertThat(DatePhrases.resolveStrict("2026-12-05", null).precision()).isEqualTo(DatePhrases.Precision.DAY);
  }
}
