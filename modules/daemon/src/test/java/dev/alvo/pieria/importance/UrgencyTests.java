package dev.alvo.pieria.importance;

import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrgencyTests {

  static final ZoneId UTC = ZoneOffset.UTC;
  static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");
  static final Urgency.Thresholds T = new Urgency.Thresholds(3, 2, 7);

  @ParameterizedTest
  @CsvSource({"2026-12-03,0,true,due today", "2026-12-04,1,true,due tomorrow", "2026-12-06,3,true,due in 3 days",
    "2026-12-07,4,false,due in 4 days", "2026-12-02,-1,true,overdue by 1 day",
    "2026-11-26,-7,true,overdue by 7 days", "2026-11-25,-8,false,past deadline"})
  void deadlineBoundaries(String value, int days, boolean urgent, String label) {
    var p = Urgency.place(eff(Importance.HIGH, deadline(value, AnchorPrecision.DAY)), NOW, UTC, T);
    assertThat(List.of(p.days(), p.urgent(), p.label())).containsExactly(days, urgent, label);
    assertThat(p.group()).isEqualTo(urgent ? 1 : 2);
  }

  @ParameterizedTest
  @CsvSource({"2026-12-03,true,today", "2026-12-04,true,tomorrow", "2026-12-05,true,in 2 days",
    "2026-12-06,false,in 3 days", "2026-12-02,false,past", "2027-01-02,false,in 30 days"})
  void scheduledBoundaries(String value, boolean urgent, String label) {
    var p = Urgency.place(eff(Importance.NORMAL, scheduled(value, AnchorPrecision.DAY)), NOW, UTC, T);
    assertThat(p.urgent()).isEqualTo(urgent);
    assertThat(p.label()).isEqualTo(label);
    assertThat(p.important()).isFalse();
    assertThat(p.group()).isEqualTo(urgent ? 3 : 4);
  }

  @Test
  void aFarDeadlineStillSaysHowManyDays() {
    var p = Urgency.place(eff(Importance.HIGH, deadline("2027-01-02", AnchorPrecision.DAY)), NOW, UTC, T);
    assertThat(p.label()).isEqualTo("due in 30 days");
    assertThat(p.group()).isEqualTo(2);
  }

  @Test
  void aScheduledDateTimeShowsItsTimeOnTheDay() {
    var e = eff(Importance.NORMAL, scheduledAt("2026-12-03T14:30:00Z"));
    assertThat(Urgency.place(e, NOW, UTC, T).label()).isEqualTo("today 14:30");
    // the time is read in the zone: 14:30Z is 16:30 in Kyiv
    assertThat(Urgency.place(e, NOW, ZoneId.of("Europe/Kyiv"), T).label()).isEqualTo("today 16:30");
    var tomorrow = eff(Importance.NORMAL, scheduledAt("2026-12-04T14:30:00Z"));
    assertThat(Urgency.place(tomorrow, NOW, UTC, T).label()).isEqualTo("tomorrow");
  }

  @Test
  void aDeadlineDateTimeIsDueTodayWithoutATime() {
    var p = Urgency.place(eff(Importance.HIGH, deadlineAt("2026-12-03T23:30:00Z")), NOW, UTC, T);
    assertThat(p.label()).isEqualTo("due today");
  }

  @Test
  void monthDeadlineIsDueOnTheLastDayAndMonthScheduledIsInProgressUntilIt() {
    var due = Urgency.place(eff(Importance.HIGH, deadline("2026-12-01", AnchorPrecision.MONTH)), NOW, UTC, T); // due 2026-12-31
    assertThat(due.days()).isEqualTo(28);
    // "Launch in December 2026", read on 3 December: in progress, not past.
    var launch = Urgency.place(eff(Importance.HIGH, scheduled("2026-12-01", AnchorPrecision.MONTH)), NOW, UTC, T);
    assertThat(List.of(launch.days(), launch.urgent(), launch.label())).containsExactly(0, false, "this month");
    assertThat(launch.group()).isEqualTo(2);
  }

  @ParameterizedTest
  @CsvSource({"WEEK,2026-12-07,10", "WEEKEND,2026-12-12,10", "MONTH,2026-12-01,28", "YEAR,2026-01-01,28"})
  void aDeadlineIsDueOnTheLastDayOfItsPeriod(AnchorPrecision precision, String value, int days) {
    var p = Urgency.place(eff(Importance.HIGH, deadline(value, precision)), NOW, UTC, T);
    assertThat(p.days()).isEqualTo(days);
  }

  @ParameterizedTest
  @CsvSource({"WEEK,2026-12-07,4", "WEEKEND,2026-12-12,9", "MONTH,2027-01-01,29", "YEAR,2027-01-01,29"})
  void aScheduledItemStartsOnTheFirstDayOfItsPeriod(AnchorPrecision precision, String value, int days) {
    var p = Urgency.place(eff(Importance.LOW, scheduled(value, precision)), NOW, UTC, T);
    assertThat(p.days()).isEqualTo(days);
  }

  @ParameterizedTest(name = "{0} {1} read on {2}: {5}")
  @CsvSource({
    // before it starts: days to the first day, urgent within scheduled-days, always the period's name
    "WEEK,2026-12-07,2026-12-03,4,false,the week of 7 December",
    "WEEK,2026-12-07,2026-12-06,1,true,the week of 7 December",
    "WEEKEND,2026-12-12,2026-12-03,9,false,the weekend of 12 December",
    "WEEKEND,2026-12-05,2026-12-03,2,true,the weekend of 5 December",
    "MONTH,2027-01-01,2026-12-03,29,false,in January 2027",
    "MONTH,2027-01-01,2026-12-31,1,true,in January 2027",
    "YEAR,2027-01-01,2026-12-03,29,false,in 2027",
    "YEAR,2027-01-01,2026-12-30,2,true,in 2027",
    // in progress: no days left to wait; a week or weekend is urgent, a month or year is not
    "WEEK,2026-11-30,2026-12-03,0,true,this week",
    "WEEK,2026-11-30,2026-12-06,0,true,this week",
    "WEEKEND,2026-12-05,2026-12-05,0,true,this weekend",
    "WEEKEND,2026-12-05,2026-12-06,0,true,this weekend",
    "MONTH,2026-12-01,2026-12-01,0,false,this month",
    "MONTH,2026-12-01,2026-12-31,0,false,this month",
    "YEAR,2026-01-01,2026-12-03,0,false,this year",
    // after its last day: past
    "WEEK,2026-11-23,2026-12-03,-10,false,past",
    "WEEKEND,2026-11-28,2026-12-03,-5,false,past",
    "MONTH,2026-11-01,2026-12-03,-32,false,past",
    "YEAR,2025-01-01,2026-12-03,-701,false,past"})
  void aScheduledPeriodIsUpcomingInProgressOrPast(AnchorPrecision precision, String value, String today, int days,
                                                  boolean urgent, String label) {
    var at = Instant.parse(today + "T10:00:00Z");
    var p = Urgency.place(eff(Importance.NORMAL, scheduled(value, precision)), at, UTC, T);
    assertThat(List.of(p.days(), p.urgent(), p.label())).containsExactly(days, urgent, label);
    assertThat(p.group()).isEqualTo(urgent ? 3 : 4);
  }

  @ParameterizedTest
  @CsvSource({"WEEK,2026-12-14,due the week of 14 December", "WEEKEND,2026-12-12,due the weekend of 12 December",
    "MONTH,2027-03-01,due in March 2027", "YEAR,2027-01-01,due in 2027",
    "WEEK,2027-01-04,due the week of 4 January 2027"})
  void aDistantPeriodDeadlineIsNamedByItsPeriod(AnchorPrecision precision, String value, String label) {
    var p = Urgency.place(eff(Importance.HIGH, deadline(value, precision)), NOW, UTC, T);
    assertThat(p.urgent()).isFalse();
    assertThat(p.label()).isEqualTo(label);
  }

  @ParameterizedTest
  @CsvSource({"WEEK,2026-12-14,the week of 14 December", "WEEKEND,2026-12-12,the weekend of 12 December",
    "MONTH,2027-03-01,in March 2027", "YEAR,2027-01-01,in 2027", "WEEK,2027-01-04,the week of 4 January 2027"})
  void aDistantPeriodScheduledItemIsNamedByItsPeriod(AnchorPrecision precision, String value, String label) {
    var p = Urgency.place(eff(Importance.NORMAL, scheduled(value, precision)), NOW, UTC, T);
    assertThat(p.urgent()).isFalse();
    assertThat(p.label()).isEqualTo(label);
  }

  @Test
  void anUrgentPeriodDeadlineUsesTheFixedLabels() {
    // the week of 30 November ends on Sunday 6 December: three days away
    var p = Urgency.place(eff(Importance.HIGH, deadline("2026-11-30", AnchorPrecision.WEEK)), NOW, UTC, T);
    assertThat(List.of(p.days(), p.urgent(), p.label())).containsExactly(3, true, "due in 3 days");
  }

  @Test
  void zoneDecidesWhichDayADateTimeFallsOn() {
    var e = eff(Importance.HIGH, deadlineAt("2026-12-04T23:30:00Z"));
    // 21:00Z is 23:00 in Kyiv on Dec 3; the deadline is 01:30 on Dec 5 in Kyiv → 2 days
    assertThat(Urgency.place(e, Instant.parse("2026-12-03T21:00:00Z"), ZoneId.of("Europe/Kyiv"), T).days()).isEqualTo(2);
    assertThat(Urgency.place(e, Instant.parse("2026-12-03T21:00:00Z"), UTC, T).days()).isEqualTo(1);
  }

  @Test
  void unresolvedAnchorIsNeverUrgent() {
    var unresolved = new Anchor(AnchorKind.DEADLINE, AnchorStatus.UNRESOLVED, null, null, "soon");
    var p = Urgency.place(eff(Importance.HIGH, unresolved), NOW, UTC, T);
    assertThat(p.label()).isEqualTo("date unclear");
    assertThat(p.urgent()).isFalse();
    assertThat(p.days()).isNull();
    assertThat(p.group()).isEqualTo(2);
    var scheduled = new Anchor(AnchorKind.SCHEDULED, AnchorStatus.UNRESOLVED, null, null, "sometime");
    var q = Urgency.place(eff(Importance.NORMAL, scheduled), NOW, UTC, T);
    assertThat(q.label()).isEqualTo("date unclear");
    assertThat(q.group()).isEqualTo(4);
  }

  @Test
  void noAnchorHasNoLabelAndNoDays() {
    var p = Urgency.place(eff(Importance.HIGH, Anchor.NONE), NOW, UTC, T);
    assertThat(p.label()).isNull();
    assertThat(p.days()).isNull();
    assertThat(p.urgent()).isFalse();
    assertThat(p.group()).isEqualTo(2);
  }

  @Test
  void importanceAloneDecidesTheImportantAxis() {
    var urgent = deadline("2026-12-04", AnchorPrecision.DAY);
    assertThat(Urgency.place(eff(Importance.HIGH, urgent), NOW, UTC, T).group()).isEqualTo(1);
    assertThat(Urgency.place(eff(Importance.NORMAL, urgent), NOW, UTC, T).group()).isEqualTo(3);
    assertThat(Urgency.place(eff(Importance.LOW, urgent), NOW, UTC, T).group()).isEqualTo(3);
    assertThat(Urgency.place(eff(Importance.HIGH, Anchor.NONE), NOW, UTC, T).group()).isEqualTo(2);
    assertThat(Urgency.place(eff(Importance.NORMAL, Anchor.NONE), NOW, UTC, T).group()).isEqualTo(4);
  }

  @Test
  void asOfInThePastComputesAgainstThatDay() {
    var e = eff(Importance.HIGH, deadline("2026-10-02", AnchorPrecision.DAY));
    var then = Urgency.place(e, Instant.parse("2026-10-01T09:00:00Z"), UTC, T);
    assertThat(List.of(then.days(), then.label(), then.group())).containsExactly(1, "due tomorrow", 1);
    var now = Urgency.place(e, NOW, UTC, T);
    assertThat(now.label()).isEqualTo("past deadline");
    assertThat(now.group()).isEqualTo(2);
  }

  @Test
  void thresholdsComeFromTheProperties() {
    var p = new ImportanceProperties("", 5, 4, 9, "", 20, 3, 5000L, true);
    assertThat(Urgency.Thresholds.of(p)).isEqualTo(new Urgency.Thresholds(5, 4, 9));
  }

  @Test
  void personOverridesWin() {
    var e = Urgency.effective(assessment(Importance.LOW, Anchor.NONE),
      attention(Importance.HIGH, AnchorKind.DEADLINE, "2026-12-04", false));
    assertThat(List.of(e.importance(), e.importanceSetBy(), e.anchor().kind(), e.anchorSetBy()))
      .containsExactly(Importance.HIGH, "person", AnchorKind.DEADLINE, "person");
    assertThat(e.anchor().status()).isEqualTo(AnchorStatus.RESOLVED);
    assertThat(e.anchor().value()).isEqualTo("2026-12-04");
    assertThat(e.anchor().precision()).isEqualTo(AnchorPrecision.DAY);
    var cleared = Urgency.effective(assessment(Importance.LOW, deadlineAnchor("2026-12-04")),
      attention(null, AnchorKind.NONE, null, false));
    assertThat(cleared.anchor().kind()).isEqualTo(AnchorKind.NONE); // "no date" override
    assertThat(cleared.anchorSetBy()).isEqualTo("person");
    assertThat(cleared.importance()).isEqualTo(Importance.LOW);
    assertThat(cleared.importanceSetBy()).isEqualTo("model");
  }

  @Test
  void theAssessmentFillsWhatThePersonLeftAlone() {
    var anchor = deadlineAnchor("2026-12-04");
    var e = Urgency.effective(assessment(Importance.NORMAL, anchor), attention(null, null, null, true));
    assertThat(e.importance()).isEqualTo(Importance.NORMAL);
    assertThat(e.anchor()).isEqualTo(anchor);
    assertThat(List.of(e.importanceSetBy(), e.anchorSetBy())).containsExactly("model", "model");
    assertThat(e.pinned()).isTrue();
    var none = Urgency.effective(assessment(Importance.NORMAL, anchor), null);
    assertThat(none.pinned()).isFalse();
    assertThat(none.dismissedAt()).isNull();
  }

  @Test
  void aRuleAssessmentIsSetByRule() {
    var a = new Assessment("m", "p", Importance.HIGH, deadlineAnchor("2026-12-04"), "r", "rule", null, null, null, "h", NOW);
    var e = Urgency.effective(a, null);
    assertThat(List.of(e.importanceSetBy(), e.anchorSetBy())).containsExactly("rule", "rule");
  }

  @Test
  void dismissedAtComesFromTheAttention() {
    var at = Instant.parse("2026-12-02T08:00:00Z");
    var attn = new Attention("m", "p", null, null, null, null, false, at, at);
    assertThat(Urgency.effective(assessment(Importance.HIGH, Anchor.NONE), attn).dismissedAt()).isEqualTo(at);
  }

  @Test
  void anAssessmentIsRequired() {
    assertThatThrownBy(() -> Urgency.effective(null, null)).isInstanceOf(NullPointerException.class);
  }

  @Test
  void groupOneOrdersPinnedThenMostOverdueThenSoonest() {
    var pinned = ranked("p", Importance.HIGH, deadline("2026-12-06", AnchorPrecision.DAY), true, null);   // due in 3
    var overdue5 = ranked("a", Importance.HIGH, deadline("2026-11-28", AnchorPrecision.DAY), false, null);
    var overdue1 = ranked("b", Importance.HIGH, deadline("2026-12-02", AnchorPrecision.DAY), false, null);
    var today = ranked("c", Importance.HIGH, deadline("2026-12-03", AnchorPrecision.DAY), false, null);
    var tomorrow = ranked("d", Importance.HIGH, deadline("2026-12-04", AnchorPrecision.DAY), false, null);
    var sorted = List.of(tomorrow, overdue1, pinned, today, overdue5).stream().sorted(Urgency.order(1)).toList();
    assertThat(sorted).extracting(Urgency.Ranked::memoryId).containsExactly("p", "a", "b", "c", "d");
  }

  @Test
  void groupOneBreaksDayTiesByImportanceThenId() {
    var dueDay = deadline("2026-12-04", AnchorPrecision.DAY);
    var high = ranked("z", Importance.HIGH, dueDay, false, null);
    var normalB = ranked("b", Importance.NORMAL, dueDay, false, null);
    var normalA = ranked("a", Importance.NORMAL, dueDay, false, null);
    var low = ranked("0", Importance.LOW, dueDay, false, null);
    var sorted = List.of(low, normalB, high, normalA).stream().sorted(Urgency.order(3)).toList();
    assertThat(sorted).extracting(Urgency.Ranked::memoryId).containsExactly("z", "a", "b", "0");
  }

  @Test
  void groupFourOrdersUpcomingThenNormalBeforeLowThenNewest() {
    var pinned = ranked("pin", Importance.LOW, Anchor.NONE, true, Instant.parse("2026-01-01T00:00:00Z"));
    var soon = ranked("soon", Importance.LOW, scheduledAnchor("2026-12-10"), false, Instant.parse("2026-01-01T00:00:00Z"));
    var later = ranked("later", Importance.NORMAL, scheduledAnchor("2026-12-20"), false, Instant.parse("2026-02-01T00:00:00Z"));
    var past = ranked("past", Importance.NORMAL, scheduledAnchor("2026-11-20"), false, Instant.parse("2026-12-01T00:00:00Z"));
    var normalOld = ranked("n-old", Importance.NORMAL, Anchor.NONE, false, Instant.parse("2026-03-01T00:00:00Z"));
    var normalNew = ranked("n-new", Importance.NORMAL, Anchor.NONE, false, Instant.parse("2026-06-01T00:00:00Z"));
    var lowNew = ranked("l-new", Importance.LOW, Anchor.NONE, false, Instant.parse("2026-11-01T00:00:00Z"));
    var sameTimeB = ranked("tie-b", Importance.NORMAL, Anchor.NONE, false, Instant.parse("2026-03-01T00:00:00Z"));
    var sorted = List.of(lowNew, normalOld, past, later, normalNew, soon, pinned, sameTimeB)
      .stream().sorted(Urgency.order(4)).toList();
    assertThat(sorted).extracting(Urgency.Ranked::memoryId)
      .containsExactly("pin", "soon", "later", "past", "n-new", "n-old", "tie-b", "l-new");
  }

  @Test
  void groupTwoUsesTheSameOrderAsGroupFour() {
    var dated = ranked("dated", Importance.HIGH, deadline("2026-12-20", AnchorPrecision.DAY), false, Instant.parse("2026-01-01T00:00:00Z"));
    var undated = ranked("undated", Importance.HIGH, Anchor.NONE, false, Instant.parse("2026-12-01T00:00:00Z"));
    var sorted = List.of(undated, dated).stream().sorted(Urgency.order(2)).toList();
    assertThat(sorted).extracting(Urgency.Ranked::memoryId).containsExactly("dated", "undated");
  }

  @Test
  void anUnknownGroupHasNoOrder() {
    assertThatThrownBy(() -> Urgency.order(0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> Urgency.order(5)).isInstanceOf(IllegalArgumentException.class);
  }

  // ---- helpers ----

  static Urgency.Effective eff(Importance importance, Anchor anchor) {
    return new Urgency.Effective(importance, "model", anchor, "model", false, null);
  }

  static Anchor deadline(String value, AnchorPrecision precision) {
    return new Anchor(AnchorKind.DEADLINE, AnchorStatus.RESOLVED, value, precision, null);
  }

  static Anchor scheduled(String value, AnchorPrecision precision) {
    return new Anchor(AnchorKind.SCHEDULED, AnchorStatus.RESOLVED, value, precision, null);
  }

  static Anchor deadlineAt(String value) {
    return deadline(value, AnchorPrecision.DATETIME);
  }

  static Anchor scheduledAt(String value) {
    return scheduled(value, AnchorPrecision.DATETIME);
  }

  static Anchor deadlineAnchor(String value) {
    return deadline(value, AnchorPrecision.DAY);
  }

  static Anchor scheduledAnchor(String value) {
    return scheduled(value, AnchorPrecision.DAY);
  }

  static Assessment assessment(Importance importance, Anchor anchor) {
    return new Assessment("m", "p", importance, anchor, "reason", "local", "model-x", null, null, "hash", NOW);
  }

  static Attention attention(Importance importance, AnchorKind kind, String value, boolean pinned) {
    return new Attention("m", "p", importance, kind, value, value == null ? null : AnchorPrecision.DAY, pinned, null, NOW);
  }

  static Urgency.Ranked ranked(String id, Importance importance, Anchor anchor, boolean pinned, Instant statedAt) {
    var e = new Urgency.Effective(importance, "model", anchor, "model", pinned, null);
    return new Urgency.Ranked(id, e, Urgency.place(e, NOW, UTC, T), statedAt);
  }
}
