package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.AnchorStatus;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** Turning the model's quoted date phrase into an anchor, in Java. */
class AnchorResolverTests {

  private static final LocalDate STATED = LocalDate.parse("2026-12-03");
  private static final Instant AT = Instant.parse("2026-12-03T10:00:00Z");

  private static ModelJudgement j(AnchorKind kind, String phrase) {
    return new ModelJudgement(Importance.NORMAL, kind, phrase, "because");
  }

  private static Memory fact(String content) {
    return Memory.of(MemoryType.FACT, content, "s", null, null);
  }

  private static Memory event(String content, String occurredAt) {
    return Memory.of(MemoryType.EVENT, content, "s", null, "{\"occurred_at\":\"" + occurredAt + "\"}");
  }

  @Test
  void resolvesAQuotedPhraseAgainstTheStatedDay() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.DEADLINE, "tomorrow"), fact("Pay the fee by tomorrow"), STATED, AT);

    assertThat(a).isEqualTo(
      new Anchor(AnchorKind.DEADLINE, AnchorStatus.RESOLVED, "2026-12-04", AnchorPrecision.DAY, "tomorrow"));
  }

  @Test
  void thePhraseIsMatchedAgainstTheContentIgnoringCase() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.SCHEDULED, "tomorrow"), fact("Dentist TOMORROW"), STATED, AT);

    assertThat(a.status()).isEqualTo(AnchorStatus.RESOLVED);
    assertThat(a.kind()).isEqualTo(AnchorKind.SCHEDULED);
    assertThat(a.value()).isEqualTo("2026-12-04");
  }

  @Test
  void aPhraseInsideALongerNumberOrDateIsNotQuoted() {
    Memory pay = fact("Pay by 2026-12-05");

    assertThat(AnchorResolver.resolve(j(AnchorKind.DEADLINE, "2026"), pay, STATED, AT).status())
      .isEqualTo(AnchorStatus.UNRESOLVED);
    assertThat(AnchorResolver.resolve(j(AnchorKind.DEADLINE, "12-05"), pay, STATED, AT).status())
      .isEqualTo(AnchorStatus.UNRESOLVED);
    assertThat(AnchorResolver.resolve(j(AnchorKind.DEADLINE, "026"), fact("Due in 2026"), STATED, AT).status())
      .isEqualTo(AnchorStatus.UNRESOLVED);
  }

  @Test
  void aPhraseBoundedByPunctuationOrTheEndIsQuoted() {
    Anchor date = AnchorResolver.resolve(j(AnchorKind.DEADLINE, "2026-12-05"), fact("Pay by 2026-12-05."), STATED, AT);
    Anchor tomorrow = AnchorResolver.resolve(j(AnchorKind.SCHEDULED, "tomorrow"), fact("Do it tomorrow, please"),
      STATED, AT);

    assertThat(date).isEqualTo(
      new Anchor(AnchorKind.DEADLINE, AnchorStatus.RESOLVED, "2026-12-05", AnchorPrecision.DAY, "2026-12-05"));
    assertThat(tomorrow.status()).isEqualTo(AnchorStatus.RESOLVED);
    assertThat(tomorrow.value()).isEqualTo("2026-12-04");
  }

  @Test
  void oneCleanOccurrenceIsEnough() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.DEADLINE, "2026"), fact("Pay by 2026-12-05 the 2026 dues"),
      STATED, AT);

    assertThat(a.status()).isEqualTo(AnchorStatus.RESOLVED);
    assertThat(a.precision()).isEqualTo(AnchorPrecision.YEAR);
    assertThat(a.value()).isEqualTo("2026-01-01");
  }

  @Test
  void phraseMissingFromContentStaysUnresolved() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.DEADLINE, "by Friday"), fact("Pay the fee by 2026-12-05"), STATED, AT);

    assertThat(a.status()).isEqualTo(AnchorStatus.UNRESOLVED);
    assertThat(a.kind()).isEqualTo(AnchorKind.DEADLINE);
    assertThat(a.value()).isNull();
    assertThat(a.precision()).isNull();
    assertThat(a.phrase()).isEqualTo("by Friday");
  }

  @Test
  void fuzzyPhraseStaysUnresolved() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.SCHEDULED, "next summer"), fact("Trip planned for next summer"),
      STATED, AT);

    assertThat(a).isEqualTo(new Anchor(AnchorKind.SCHEDULED, AnchorStatus.UNRESOLVED, null, null, "next summer"));
  }

  @Test
  void aDatedKindWithABlankPhraseIsUnresolved() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.DEADLINE, ""), fact("Pay the fee"), STATED, AT);

    assertThat(a.status()).isEqualTo(AnchorStatus.UNRESOLVED);
    assertThat(a.kind()).isEqualTo(AnchorKind.DEADLINE);
    assertThat(a.value()).isNull();
  }

  @Test
  void aPeriodIsStoredAsItsFirstDay() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.DEADLINE, "next week"), fact("Report is due next week"), STATED, AT);

    assertThat(a.status()).isEqualTo(AnchorStatus.RESOLVED);
    assertThat(a.precision()).isEqualTo(AnchorPrecision.WEEK);
    assertThat(a.value()).isEqualTo("2026-12-07");
  }

  @Test
  void aDateTimeIsStoredAsAnOffsetDateTime() {
    String phrase = "2026-12-10T15:00:00+02:00";
    Anchor a = AnchorResolver.resolve(j(AnchorKind.SCHEDULED, phrase), fact("Call at " + phrase), STATED, AT);

    assertThat(a.status()).isEqualTo(AnchorStatus.RESOLVED);
    assertThat(a.precision()).isEqualTo(AnchorPrecision.DATETIME);
    assertThat(a.value()).isEqualTo(OffsetDateTime.parse(phrase).toString());
  }

  @Test
  void futureOccurredAtBecomesScheduledWhenTheModelGaveNoAnchor() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.NONE, ""), event("Team offsite", "2026-12-10"), STATED, AT);

    assertThat(a).isEqualTo(new Anchor(AnchorKind.SCHEDULED, AnchorStatus.RESOLVED, "2026-12-10",
      AnchorPrecision.DAY, null));
  }

  @Test
  void pastOccurredAtStaysNone() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.NONE, ""), event("Team offsite", "2026-12-02"), STATED, AT);

    assertThat(a).isEqualTo(Anchor.NONE);
  }

  @Test
  void occurredAtOnTheAssessmentDayIsNotInTheFuture() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.NONE, ""), event("Team offsite", "2026-12-03"), STATED, AT);

    assertThat(a).isEqualTo(Anchor.NONE);
  }

  @Test
  void aFutureOccurredAtOnAFactIsIgnored() {
    Memory fact = Memory.of(MemoryType.FACT, "Offsite", "s", null, "{\"occurred_at\":\"2026-12-10\"}");

    assertThat(AnchorResolver.resolve(j(AnchorKind.NONE, ""), fact, STATED, AT)).isEqualTo(Anchor.NONE);
  }

  @Test
  void theModelsAnchorWinsOverOccurredAt() {
    Anchor a = AnchorResolver.resolve(j(AnchorKind.DEADLINE, "tomorrow"),
      event("Submit the form tomorrow", "2026-12-10"), STATED, AT);

    assertThat(a.kind()).isEqualTo(AnchorKind.DEADLINE);
    assertThat(a.value()).isEqualTo("2026-12-04");
  }
}
