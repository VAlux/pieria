package dev.alvo.pieria.importance;

import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.Anchor;
import dev.alvo.pieria.domain.importance.Attention;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.profile.Profile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static dev.alvo.pieria.importance.NowFixture.AS_OF;
import static dev.alvo.pieria.importance.NowFixture.AS_OF_INSTANT;
import static dev.alvo.pieria.importance.NowFixture.deadline;
import static dev.alvo.pieria.importance.NowFixture.scheduled;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Now screen, over a real temp-file SQLite store. */
class NowServiceTests {

  private NowFixture fx;
  private Profile p;

  @BeforeEach
  void setUp() throws Exception {
    fx = new NowFixture();
    p = fx.profile("now");
  }

  @AfterEach
  void tearDown() throws Exception {
    fx.close();
  }

  private NowView read(String name) {
    return fx.now.now(name, AS_OF, null, 20, null, false);
  }

  private static List<String> contents(NowView.GroupView group) {
    return group.items().stream().map(NowView.ItemView::content).toList();
  }

  @Test
  void groupsComeInOrderWithTheirCounts() {
    fx.assess(p, fx.fact(p, "tax return"), Importance.HIGH, deadline("2030-06-16"));
    fx.assess(p, fx.fact(p, "learn piano"), Importance.HIGH, Anchor.NONE);
    fx.assess(p, fx.fact(p, "return the library book"), Importance.NORMAL, deadline("2030-06-16"));
    fx.assess(p, fx.fact(p, "tea is nice"), Importance.NORMAL, Anchor.NONE);

    NowView view = read("now");

    assertThat(view.asOf()).isEqualTo(AS_OF_INSTANT);
    assertThat(view.groups()).extracting(NowView.GroupView::group).containsExactly(1, 2, 3, 4);
    assertThat(view.groups()).extracting(NowView.GroupView::title).containsExactly("Important and urgent",
      "Important, not urgent", "Urgent, not important", "Neither");
    assertThat(view.groups()).extracting(NowView.GroupView::count).containsExactly(1L, 1L, 1L, 1L);
    assertThat(contents(view.groups().get(0))).containsExactly("tax return");
    assertThat(contents(view.groups().get(1))).containsExactly("learn piano");
    assertThat(contents(view.groups().get(2))).containsExactly("return the library book");
    assertThat(contents(view.groups().get(3))).containsExactly("tea is nice");
    NowView.ItemView urgent = view.groups().get(0).items().getFirst();
    assertThat(urgent.urgency()).isEqualTo("due tomorrow");
    assertThat(urgent.urgent()).isTrue();
    assertThat(urgent.days()).isEqualTo(1);
    assertThat(urgent.importance()).isEqualTo(Importance.HIGH);
    assertThat(urgent.importanceSetBy()).isEqualTo("model");
    assertThat(urgent.reason()).isEqualTo("because");
  }

  @Test
  void unassessedMemoriesAreCountedNotPlaced() {
    fx.fact(p, "first");
    fx.fact(p, "second");

    NowView view = read("now");

    assertThat(view.waiting()).isEqualTo(2);
    assertThat(view.failed()).isZero();
    assertThat(view.groups()).hasSize(4).allSatisfy(group -> {
      assertThat(group.count()).isZero();
      assertThat(group.items()).isEmpty();
      assertThat(group.nextCursor()).isNull();
    });
  }

  @Test
  void pagingWithinAGroup() {
    IntStream.range(0, 25).forEach(i -> fx.assess(p, fx.fact(p, "note " + i), Importance.NORMAL, Anchor.NONE));

    NowView first = fx.now.now("now", AS_OF, null, 20, null, false);
    NowView.GroupView firstPage = first.groups().get(3);
    NowView second = fx.now.now("now", AS_OF, 4, 20, firstPage.nextCursor(), false);

    assertThat(firstPage.count()).isEqualTo(25);
    assertThat(firstPage.items()).hasSize(20);
    assertThat(firstPage.nextCursor()).isEqualTo("20");
    assertThat(second.groups()).hasSize(1);
    NowView.GroupView secondPage = second.groups().getFirst();
    assertThat(secondPage.group()).isEqualTo(4);
    assertThat(secondPage.count()).isEqualTo(25);
    assertThat(secondPage.items()).hasSize(5);
    assertThat(secondPage.nextCursor()).isNull();
    assertThat(java.util.stream.Stream.concat(firstPage.items().stream(), secondPage.items().stream())
      .map(NowView.ItemView::memoryId).distinct()).hasSize(25);
  }

  @Test
  void aGroupAskedForAloneIsTheOnlyOneReturned() {
    fx.assess(p, fx.fact(p, "learn piano"), Importance.HIGH, Anchor.NONE);
    fx.assess(p, fx.fact(p, "tea is nice"), Importance.NORMAL, Anchor.NONE);

    NowView view = fx.now.now("now", AS_OF, 2, 20, null, false);

    assertThat(view.groups()).extracting(NowView.GroupView::group).containsExactly(2);
    assertThat(contents(view.groups().getFirst())).containsExactly("learn piano");
  }

  @Test
  void subtreeScopeWithOwnerLabelsOnlyForSeveralSpaces() {
    Profile child = fx.child("now-child", p);
    Profile unrelated = fx.profile("now-unrelated");
    fx.assess(p, fx.fact(p, "parent note"), Importance.NORMAL, Anchor.NONE);
    fx.assess(child, fx.fact(child, "child note"), Importance.NORMAL, Anchor.NONE);
    fx.assess(unrelated, fx.fact(unrelated, "somebody else"), Importance.NORMAL, Anchor.NONE);

    NowView parentView = read("now");
    NowView childView = read("now-child");

    assertThat(parentView.multiSpace()).isTrue();
    assertThat(parentView.groups().get(3).items())
      .extracting(NowView.ItemView::content, NowView.ItemView::profile)
      .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("parent note", "now"),
        org.assertj.core.groups.Tuple.tuple("child note", "now-child"));
    assertThat(childView.multiSpace()).isFalse();
    assertThat(childView.groups().get(3).items()).extracting(NowView.ItemView::content).containsExactly("child note");
    assertThat(childView.groups().get(3).items()).extracting(NowView.ItemView::profile).containsOnlyNulls();
  }

  @Test
  void supersededAndForgottenNeverAppear() {
    String old = fx.keyed(p, "rent is 900", "rent");
    String current = fx.keyed(p, "rent is 950", "rent");
    String forgotten = fx.fact(p, "forgotten note");
    String kept = fx.fact(p, "kept note");
    for (String id : List.of(old, current, forgotten, kept)) {
      fx.assess(p, id, Importance.NORMAL, Anchor.NONE);
    }
    fx.store.forgetMemory(p.id(), forgotten);

    NowView view = read("now");

    assertThat(contents(view.groups().get(3))).containsExactlyInAnyOrder("rent is 950", "kept note");
  }

  @Test
  void upcomingValidityShowsBeforeItStarts() {
    Instant starts = AS_OF_INSTANT.plusSeconds(3 * 86400L);
    String id = fx.factValid(p, "the conference starts", starts, null);
    fx.assess(p, id, Importance.HIGH, scheduled("2030-06-18"));

    NowView view = read("now");

    // Three days out is beyond the two-day scheduled threshold: important, not yet urgent.
    assertThat(view.groups().get(1).items()).singleElement().satisfies(item -> {
      assertThat(item.memoryId()).isEqualTo(id);
      assertThat(item.urgency()).isEqualTo("in 3 days");
      assertThat(item.days()).isEqualTo(3);
      assertThat(item.urgent()).isFalse();
    });
  }

  @Test
  void asOfInThePastReadsThatDaysMemoriesAndUrgency() {
    String ending = fx.factValid(p, "pay the invoice", Instant.parse("2026-01-01T00:00:00Z"),
      Instant.parse("2026-01-10T00:00:00Z"));
    String lasting = fx.factValid(p, "file the report", Instant.parse("2026-01-01T00:00:00Z"), null);
    fx.assess(p, ending, Importance.HIGH, deadline("2026-01-07"));
    fx.assess(p, lasting, Importance.HIGH, deadline("2026-01-07"));

    NowView past = fx.now.now("now", "2026-01-05T12:00:00Z", null, 20, null, false);
    NowView today = read("now");

    assertThat(past.asOf()).isEqualTo(Instant.parse("2026-01-05T12:00:00Z"));
    assertThat(contents(past.groups().get(0))).containsExactlyInAnyOrder("pay the invoice", "file the report");
    assertThat(past.groups().get(0).items()).extracting(NowView.ItemView::urgency).containsOnly("due in 2 days");
    assertThat(today.groups().get(0).items()).isEmpty();
    assertThat(contents(today.groups().get(1))).containsExactly("file the report");
    assertThat(today.groups().get(1).items().getFirst().urgency()).isEqualTo("past deadline");
  }

  @Test
  void aPastViewLeavesOutWhatWasStatedAfterIt() {
    String announced = fx.store.store(p.id(), Memory.of(MemoryType.FACT, "the office moves in March", "s", null,
        "{\"stated_at\":\"2025-12-01T00:00:00Z\"}").withValidity(Instant.parse("2026-03-01T00:00:00Z"), null, null))
      .stored().id();
    String storedToday = fx.fact(p, "a note stored today");
    fx.assess(p, announced, Importance.NORMAL, Anchor.NONE);
    fx.assess(p, storedToday, Importance.NORMAL, Anchor.NONE);

    NowView past = fx.now.now("now", "2026-01-05T12:00:00Z", null, 20, null, false);

    assertThat(past.groups()).flatExtracting(NowView.GroupView::items).extracting(NowView.ItemView::content)
      .containsExactly("the office moves in March");
    assertThat(contents(read("now").groups().get(3)))
      .containsExactlyInAnyOrder("the office moves in March", "a note stored today");
  }

  @Test
  void dismissedItemsAreHiddenUnlessAsked() {
    String hidden = fx.fact(p, "hidden note");
    fx.assess(p, hidden, Importance.NORMAL, Anchor.NONE);
    fx.assess(p, fx.fact(p, "shown note"), Importance.NORMAL, Anchor.NONE);
    fx.store.saveAttention(new Attention(hidden, p.id(), null, null, null, null, false, AS_OF_INSTANT, AS_OF_INSTANT));

    NowView plain = read("now");
    NowView all = fx.now.now("now", AS_OF, null, 20, null, true);

    assertThat(contents(plain.groups().get(3))).containsExactly("shown note");
    assertThat(plain.groups().get(3).count()).isEqualTo(1);
    assertThat(contents(all.groups().get(3))).containsExactlyInAnyOrder("shown note", "hidden note");
    assertThat(all.groups().get(3).items()).filteredOn(NowView.ItemView::dismissed)
      .extracting(NowView.ItemView::content).containsExactly("hidden note");
  }

  @Test
  void nowLabelsAClusterMemoryWithItsSources() {
    String id = fx.store.store(p.id(), Memory.of(MemoryType.FACT, "a synthesis", "s", null,
      "{\"derivedFrom\":[{\"sourceId\":\"jira-a\",\"harvester\":\"jira\",\"trust\":\"untrusted\"}]}"))
      .stored().id();
    fx.assess(p, id, Importance.NORMAL, Anchor.NONE);

    NowView view = read("now");

    assertThat(view.groups().get(3).items()).extracting(NowView.ItemView::sourceLabel)
      .containsExactly("derived from: untrusted · jira · jira-a");
  }

  @Test
  void aPinnedItemLeadsItsGroupAndAPersonValueIsLabelledSo() {
    fx.assess(p, fx.fact(p, "soon"), Importance.NORMAL, Anchor.NONE);
    String pinned = fx.fact(p, "pinned");
    fx.assess(p, pinned, Importance.LOW, Anchor.NONE);
    fx.store.saveAttention(new Attention(pinned, p.id(), Importance.NORMAL, null, null, null, true, null,
      AS_OF_INSTANT));

    NowView view = read("now");

    NowView.ItemView first = view.groups().get(3).items().getFirst();
    assertThat(first.memoryId()).isEqualTo(pinned);
    assertThat(first.pinned()).isTrue();
    assertThat(first.importance()).isEqualTo(Importance.NORMAL);
    assertThat(first.importanceSetBy()).isEqualTo("person");
  }

  @Test
  void invalidArgumentsAreRejectedAndAnUnknownSpaceIsNotFound() {
    assertThatThrownBy(() -> fx.now.now("now", AS_OF, null, 0, null, false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("now", AS_OF, null, 201, null, false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("now", AS_OF, 0, 20, null, false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("now", AS_OF, 5, 20, null, false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("now", AS_OF, 4, 20, "-1", false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("now", AS_OF, 4, 20, "soon", false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("now", "yesterday", null, 20, null, false))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.now.now("nobody", AS_OF, null, 20, null, false))
      .isInstanceOf(NotFoundException.class);
    assertThat(fx.now.now("now", AS_OF, null, 200, null, false).groups()).hasSize(4);
  }

  @Test
  void aDisputedMemoryIsMarkedWithoutMovingOrLosingItsCorrections() {
    String tax = fx.fact(p, "tax is due on Monday"), other = fx.fact(p, "tax is due in July"), tea = fx.fact(p, "tea is nice");
    for (String id : List.of(tax, other, tea)) {
      fx.assess(p, id, Importance.HIGH, id.equals(tax) ? deadline("2030-06-16") : Anchor.NONE);
    }
    NowView before = read("now");
    var snapshot = fx.store.temporalSnapshot(null, null);
    fx.store.openDispute(p.id(), fx.store.selectedValidity(tax, snapshot).getFirst().revisionId(),
      fx.store.selectedValidity(other, snapshot).getFirst().revisionId(), "Two dates");

    NowView after = read("now");

    for (int group = 0; group < 4; group++) {
      assertThat(contents(after.groups().get(group))).isEqualTo(contents(before.groups().get(group)));
    }
    assertThat(after.groups().stream().flatMap(g -> g.items().stream()).filter(NowView.ItemView::disputed))
      .extracting(NowView.ItemView::memoryId).containsExactlyInAnyOrder(tax, other);
  }
}
