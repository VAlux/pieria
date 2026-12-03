package dev.alvo.pieria.importance;

import dev.alvo.pieria.api.response.ExportLineResponse.ExportAttention;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.AnchorPrecision;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.importance.AttentionChange.AnchorOverride;
import dev.alvo.pieria.importance.AttentionChange.Field;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static dev.alvo.pieria.importance.NowFixture.deadline;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The person's corrections, over a real temp-file SQLite store. */
class AttentionServiceTests {

  private NowFixture fx;
  private Profile p;

  @BeforeEach
  void setUp() throws Exception {
    fx = new NowFixture();
    p = fx.profile("attn");
  }

  @AfterEach
  void tearDown() throws Exception {
    fx.close();
  }

  private static AttentionChange importance(Importance value) {
    return new AttentionChange(Field.set(value), null, null, null);
  }

  private static AttentionChange pinned(boolean value) {
    return new AttentionChange(null, null, value, null);
  }

  private static AttentionChange dismissed(boolean value) {
    return new AttentionChange(null, null, null, value);
  }

  /** The screen as it is read right now, which is what a correction responds with. */
  private NowView screen(String name, boolean includeDismissed) {
    return fx.now.now(name, null, null, 20, null, includeDismissed);
  }

  private static int groupOf(NowView view, String memoryId) {
    return view.groups().stream()
      .filter(group -> group.items().stream().anyMatch(item -> item.memoryId().equals(memoryId)))
      .mapToInt(NowView.GroupView::group).findFirst().orElse(-1);
  }

  @Test
  void overrideWinsAndClearingRestoresTheModelValue() {
    String id = fx.fact(p, "learn piano");
    fx.assess(p, id, Importance.HIGH, Anchor.NONE);

    NowView.ItemView lowered = fx.attention.correct("attn", id, importance(Importance.LOW));

    assertThat(lowered.importance()).isEqualTo(Importance.LOW);
    assertThat(lowered.importanceSetBy()).isEqualTo("person");
    assertThat(fx.store.findAttention(id)).hasValueSatisfying(a -> assertThat(a.importance()).isEqualTo(Importance.LOW));
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(4);

    NowView.ItemView restored = fx.attention.correct("attn", id,
      new AttentionChange(Field.clear(), null, null, null));

    assertThat(restored.importance()).isEqualTo(Importance.HIGH);
    assertThat(restored.importanceSetBy()).isEqualTo("model");
    assertThat(fx.store.findAttention(id)).isEmpty();
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(2);
  }

  @Test
  void movingIntoAnUrgentGroupMeansGivingItADate() {
    String id = fx.fact(p, "learn piano");
    fx.assess(p, id, Importance.HIGH, Anchor.NONE);
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(2);
    String tomorrow = LocalDate.now(ZoneOffset.UTC).plusDays(1).toString();

    NowView.ItemView dated = fx.attention.correct("attn", id, new AttentionChange(null,
      Field.set(new AnchorOverride(AnchorKind.DEADLINE, tomorrow, AnchorPrecision.DAY)), null, null));

    assertThat(dated.urgent()).isTrue();
    assertThat(dated.anchor().kind()).isEqualTo(AnchorKind.DEADLINE);
    assertThat(dated.anchor().value()).isEqualTo(tomorrow);
    assertThat(dated.anchorSetBy()).isEqualTo("person");
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(1);

    NowView.ItemView undated = fx.attention.correct("attn", id,
      new AttentionChange(null, Field.set(AnchorOverride.none()), null, null));

    assertThat(undated.anchor()).isEqualTo(Anchor.NONE);
    assertThat(undated.urgent()).isFalse();
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(2);
  }

  @Test
  void correctingAChildMemoryFromTheParentScreen() {
    Profile child = fx.child("attn-child", p);
    Profile unrelated = fx.profile("attn-unrelated");
    String id = fx.fact(child, "child note");
    String foreign = fx.fact(unrelated, "somebody else");
    fx.assess(child, id, Importance.NORMAL, Anchor.NONE);
    fx.assess(unrelated, foreign, Importance.NORMAL, Anchor.NONE);

    NowView.ItemView item = fx.attention.correct("attn", id, pinned(true));

    assertThat(item.pinned()).isTrue();
    assertThat(item.profile()).isEqualTo("attn-child");
    assertThat(fx.store.findAttention(id)).hasValueSatisfying(a -> assertThat(a.profileId()).isEqualTo(child.id()));
    for (String screen : List.of("attn", "attn-child")) {
      assertThat(screen(screen, false).groups().get(3).items())
        .filteredOn(i -> i.memoryId().equals(id)).singleElement()
        .satisfies(i -> assertThat(i.pinned()).isTrue());
    }
    assertThatThrownBy(() -> fx.attention.correct("attn", foreign, pinned(true)))
      .isInstanceOf(NotFoundException.class);
    assertThat(fx.store.findAttention(foreign)).isEmpty();
    // A parent's own memory is outside the child's subtree.
    String own = fx.fact(p, "parent note");
    assertThatThrownBy(() -> fx.attention.correct("attn-child", own, pinned(true)))
      .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> fx.attention.correct("nobody", id, pinned(true)))
      .isInstanceOf(NotFoundException.class);
  }

  @Test
  void dismissHidesAndRestoreShows() {
    String id = fx.fact(p, "noise");
    fx.assess(p, id, Importance.LOW, Anchor.NONE);

    NowView.ItemView dismissed = fx.attention.correct("attn", id, dismissed(true));

    assertThat(dismissed.dismissed()).isTrue();
    assertThat(fx.store.findAttention(id)).hasValueSatisfying(a -> assertThat(a.dismissedAt()).isNotNull());
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(-1);
    assertThat(groupOf(screen("attn", true), id)).isEqualTo(4);

    NowView.ItemView restored = fx.attention.correct("attn", id, dismissed(false));

    assertThat(restored.dismissed()).isFalse();
    assertThat(fx.store.findAttention(id)).isEmpty();
    assertThat(groupOf(screen("attn", false), id)).isEqualTo(4);
  }

  @Test
  void aChangeLeavesWhatItDoesNotMentionAlone() {
    String id = fx.fact(p, "learn piano");
    fx.assess(p, id, Importance.HIGH, Anchor.NONE);
    fx.attention.correct("attn", id, pinned(true));

    fx.attention.correct("attn", id, importance(Importance.LOW));

    assertThat(fx.store.findAttention(id)).hasValueSatisfying(a -> {
      assertThat(a.pinned()).isTrue();
      assertThat(a.importance()).isEqualTo(Importance.LOW);
    });
  }

  @Test
  void anUnassessedMemoryKeepsItsCorrectionAndIsShownFromAPlaceholder() {
    String id = fx.fact(p, "not yet judged");

    NowView.ItemView item = fx.attention.correct("attn", id, new AttentionChange(Field.set(Importance.HIGH), null,
      true, null));

    assertThat(item.importance()).isEqualTo(Importance.HIGH);
    assertThat(item.importanceSetBy()).isEqualTo("person");
    assertThat(item.pinned()).isTrue();
    assertThat(fx.store.assessments(List.of(id))).isEmpty();
    assertThat(fx.store.findAttention(id)).isPresent();

    NowView.ItemView untouched = fx.attention.correct("attn", id, new AttentionChange(Field.clear(), null, null, null));

    assertThat(untouched.importance()).isEqualTo(Importance.NORMAL);
    assertThat(untouched.importanceSetBy()).isEqualTo("model");
    assertThat(untouched.reason()).isNull();
    assertThat(fx.store.assessments(List.of(id))).isEmpty();
  }

  @Test
  void aForgottenOrUnknownMemoryIsNotFound() {
    String id = fx.fact(p, "gone");
    fx.store.forgetMemory(p.id(), id);

    assertThatThrownBy(() -> fx.attention.correct("attn", id, pinned(true))).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> fx.attention.correct("attn", "nope", pinned(true))).isInstanceOf(NotFoundException.class);
    assertThat(fx.store.findAttention(id)).isEmpty();
  }

  @Test
  void exportCarriesModelJudgementsPersonCorrectionsAndNothingForTheUnjudged() {
    String assessed = fx.fact(p, "assessed");
    String corrected = fx.fact(p, "corrected only");
    String both = fx.fact(p, "assessed and corrected");
    String neither = fx.fact(p, "neither");
    fx.assess(p, assessed, Importance.HIGH, deadline("2026-12-10"));
    fx.assess(p, both, Importance.LOW, Anchor.NONE);
    fx.store.saveAttention(new Attention(corrected, p.id(), Importance.HIGH, null, null, null, true, null,
      NowFixture.AS_OF_INSTANT));
    fx.store.saveAttention(new Attention(both, p.id(), Importance.HIGH, AnchorKind.SCHEDULED, "2026-12-09",
      AnchorPrecision.DAY, false, NowFixture.AS_OF_INSTANT, NowFixture.AS_OF_INSTANT));

    Map<String, ExportAttention> exported = fx.attention.exportAttention("attn",
      List.of(assessed, corrected, both, neither));

    assertThat(exported).containsOnlyKeys(assessed, corrected, both);
    ExportAttention model = exported.get(assessed);
    assertThat(model.importance()).isEqualTo("high");
    assertThat(model.importanceSetBy()).isEqualTo("model");
    assertThat(model.anchor().kind()).isEqualTo("deadline");
    assertThat(model.anchor().value()).isEqualTo("2026-12-10");
    assertThat(model.anchor().setBy()).isEqualTo("model");
    assertThat(model.reason()).isEqualTo("because");
    assertThat(model.assessedAt()).isEqualTo("2026-12-01T09:00:00Z");
    assertThat(model.pinned()).isFalse();
    assertThat(model.dismissedAt()).isNull();

    ExportAttention person = exported.get(corrected);
    assertThat(person.importance()).isEqualTo("high");
    assertThat(person.importanceSetBy()).isEqualTo("person");
    assertThat(person.anchor()).isNull();
    assertThat(person.reason()).isNull();
    assertThat(person.assessedAt()).isNull();
    assertThat(person.pinned()).isTrue();

    ExportAttention overridden = exported.get(both);
    assertThat(overridden.importance()).isEqualTo("high");
    assertThat(overridden.importanceSetBy()).isEqualTo("person");
    assertThat(overridden.anchor().kind()).isEqualTo("scheduled");
    assertThat(overridden.anchor().setBy()).isEqualTo("person");
    assertThat(overridden.dismissedAt()).isEqualTo("2030-06-15T12:00:00Z");
    assertThat(overridden.reason()).isEqualTo("because");
  }

  @Test
  void exportForAnUnknownSpaceIsNotFoundAndForNoMemoriesIsEmpty() {
    assertThat(fx.attention.exportAttention("attn", List.of())).isEmpty();
    assertThatThrownBy(() -> fx.attention.exportAttention("nobody", List.of("x")))
      .isInstanceOf(NotFoundException.class);
  }

  @Test
  void anAnchorOverrideNeedsItsValue() {
    assertThatThrownBy(() -> new AnchorOverride(AnchorKind.DEADLINE, null, null))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new AnchorOverride(AnchorKind.NONE, "2026-12-10", AnchorPrecision.DAY))
      .isInstanceOf(IllegalArgumentException.class);
  }
}
