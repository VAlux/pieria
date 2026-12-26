package dev.alvo.pieria.dispute;

import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.dispute.Dispute.State;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What a dispute is over its life: append-only versions between two revisions, seen through one temporal snapshot. */
class DisputeLifecycleTests {
  @TempDir Path temp;
  private DisputeFixture fx;

  @BeforeEach void setUp() { fx = new DisputeFixture(temp); }

  @AfterEach void tearDown() { fx.close(); }

  private TemporalSnapshot now() { return fx.store.temporalSnapshot(null, null); }

  private List<Dispute> list(State state) {
    return fx.store.disputes(fx.profile, state, null, null, 50, now()).disputes();
  }

  private Optional<Dispute.History> read(String id, TemporalSnapshot snapshot) {
    return fx.store.dispute(fx.profile, id, snapshot);
  }

  @Test void reportingAPairSupersedesNeitherSideAndTheReversedPairIsTheSameDispute() {
    String own = fx.own("The office is in Kyiv"), outside = fx.outside("The office is in Lviv");

    var first = fx.store.openDispute(fx.profile, fx.revision(own), fx.revision(outside), "Two cities");
    var again = fx.store.openDispute(fx.profile, fx.revision(outside), fx.revision(own), "Another reason");

    assertThat(first.created()).isTrue();
    assertThat(again.created()).isFalse();
    assertThat(again.dispute()).isEqualTo(first.dispute());
    assertThat(again.dispute().version().reason()).isEqualTo("Two cities");
    for (String id : List.of(own, outside)) {
      assertThat(fx.store.selectedValidity(id, now())).hasSize(1).allMatch(v -> v.validTo() == null);
      assertThat(fx.store.findMemoryById(id).orElseThrow().superseded()).isFalse();
    }
  }

  @Test void explainingAndReopeningAppendVersionsAndALateWriterIsRefused() {
    Dispute opened = fx.dispute(fx.own("A"), fx.own("B"), "They differ");

    Dispute explained = fx.store.explainDispute(fx.profile, opened.id(), opened.version().id(), "Different years");
    assertThat(explained.open()).isFalse();
    assertThatThrownBy(() -> fx.store.explainDispute(fx.profile, opened.id(), opened.version().id(), "Competing"))
      .isInstanceOf(ConflictException.class);
    assertThat(list(State.OPEN)).isEmpty();
    assertThat(list(State.EXPLAINED)).containsExactly(explained);

    Dispute reopened = fx.store.reopenDispute(fx.profile, opened.id(), explained.version().id(), "Not the years");
    assertThat(list(State.OPEN)).containsExactly(reopened);
    var versions = read(opened.id(), now()).orElseThrow().versions();
    assertThat(versions).extracting(Dispute.Version::action)
      .containsExactly(Dispute.Action.OPEN, Dispute.Action.EXPLAIN, Dispute.Action.REOPEN);
    assertThat(versions).extracting(Dispute.Version::reason).containsExactly("They differ", "They differ", "Not the years");
    assertThat(versions.get(1).explanation()).isEqualTo("Different years");
    assertThatThrownBy(() -> fx.store.reopenDispute(fx.profile, opened.id(), reopened.version().id(), "again"))
      .isInstanceOf(ConflictException.class);
  }

  @Test void theKnowledgeCutoffDecidesWhetherTheExplanationIsKnown() throws Exception {
    String a = fx.own("A"), b = fx.own("B");
    Dispute opened = fx.dispute(a, b, "They differ");
    Thread.sleep(5);
    Dispute explained = fx.store.explainDispute(fx.profile, opened.id(), opened.version().id(), "Different years");
    String world = explained.version().recordedFrom().plusSeconds(1).toString();
    var before = fx.store.temporalSnapshot(world, opened.version().recordedFrom().toString());
    var after = fx.store.temporalSnapshot(world, explained.version().recordedFrom().toString());

    assertThat(fx.store.openDisputes(List.of(a), before)).hasSize(1);
    assertThat(fx.store.openDisputes(List.of(a), after)).isEmpty();
    var early = read(opened.id(), before).orElseThrow();
    assertThat(early.versions()).hasSize(1);
    // A reader there cannot know that the version later ended.
    assertThat(early.dispute().version().recordedTo()).isNull();
    assertThat(read(opened.id(), after).orElseThrow().versions()).hasSize(2);
  }

  @Test void aBoundedOverrideHidesTheDisputeOnlyWhileItLasts() {
    String base = fx.keyed("Lives in Kyiv", "home", "2026-01-01T00:00:00Z", null);
    String other = fx.own("Lives in Lviv");
    fx.dispute(base, other, "Two homes");
    fx.keyed("Lives in Odesa", "home", "2027-06-01T00:00:00Z", "2027-07-01T00:00:00Z");

    assertThat(fx.store.openDisputes(List.of(other), fx.store.temporalSnapshot("2027-05-15T00:00:00Z", null))).hasSize(1);
    assertThat(fx.store.openDisputes(List.of(other), fx.store.temporalSnapshot("2027-06-15T00:00:00Z", null))).isEmpty();
    assertThat(fx.store.openDisputes(List.of(other), fx.store.temporalSnapshot("2027-07-15T00:00:00Z", null))).hasSize(1);
  }

  @Test void aCorrectedSideEndsTheDisputeAndItsReplacementDoesNotInheritIt() throws Exception {
    String a = fx.own("Budget is 10"), b = fx.own("Budget is 20");
    Dispute opened = fx.dispute(a, b, "Two budgets");
    Thread.sleep(5);
    String replacement = fx.correct(a, "Budget is 20 too");

    assertThat(fx.notices(a, b, replacement)).isEmpty();
    assertThat(read(opened.id(), now())).isEmpty();
    var then = fx.store.temporalSnapshot(null, opened.version().recordedFrom().toString());
    assertThat(read(opened.id(), then).orElseThrow().dispute().sides()).extracting(Dispute.Side::content)
      .containsExactlyInAnyOrder("Budget is 10", "Budget is 20");
    assertThatThrownBy(() -> fx.store.explainDispute(fx.profile, opened.id(), opened.version().id(), "late"))
      .isInstanceOf(ConflictException.class);
  }

  @Test void forgettingEitherSideRemovesTheDisputeAndItsTextAtEveryCutoff() {
    String a = fx.own("A"), b = fx.own("B");
    Dispute opened = fx.dispute(a, b, "A private reason");
    var then = fx.store.temporalSnapshot(null, opened.version().recordedFrom().toString());

    fx.store.forgetMemory(fx.profile, b);

    assertThat(read(opened.id(), then)).isEmpty();
    assertThat(fx.store.openDisputes(List.of(a), then)).isEmpty();
    assertThat(fx.jdbc.sql("SELECT COUNT(*) FROM dispute_versions").query(Integer.class).single()).isZero();
  }

  @Test void aFilteredOutCounterpartLeavesNoTrace() {
    String own = fx.own("A"), outside = fx.outside("B");
    Dispute opened = fx.dispute(own, outside, "They differ");
    SourceFilter ownOnly = SourceFilter.of(List.of("user"), null);

    assertThat(fx.store.atSourceFilter(ownOnly, () -> fx.store.openDisputes(List.of(own), now()))).isEmpty();
    assertThat(fx.store.atSourceFilter(ownOnly, () -> list(State.ALL))).isEmpty();
    assertThat(fx.store.atSourceFilter(ownOnly, () -> read(opened.id(), now()))).isEmpty();
  }

  @Test void bothSidesMustBeCurrentAssertionsOfDifferentMemoriesInTheProfile() {
    String a = fx.own("A");
    String elsewhere = fx.own(fx.store.getOrCreateProfile("other").id(), "B");

    assertThatThrownBy(() -> fx.store.openDispute(fx.profile, fx.revision(a), fx.revision(a), "self"))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fx.store.openDispute(fx.profile, fx.revision(a), fx.revision(elsewhere), "cross"))
      .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> fx.store.openDispute(fx.profile, fx.revision(a), "missing", "missing"))
      .isInstanceOf(NotFoundException.class);
    assertThat(fx.jdbc.sql("SELECT COUNT(*) FROM disputes").query(Integer.class).single()).isZero();
  }

  @Test void movingAProfileKeepsItsDisputesAndDeletingItRemovesThem() {
    String child = fx.store.createProfile("child", fx.profile).id();
    String a = fx.own(child, "A"), b = fx.own(child, "B");
    Dispute opened = fx.dispute(a, b, "They differ");

    fx.store.setProfileParent(child, null);
    assertThat(fx.store.dispute(child, opened.id(), now())).isPresent();
    // It belongs to the child alone, whatever its parent.
    assertThat(read(opened.id(), now())).isEmpty();

    fx.store.deleteProfile(child);
    assertThat(fx.jdbc.sql("SELECT (SELECT COUNT(*) FROM disputes) + (SELECT COUNT(*) FROM dispute_versions)")
      .query(Integer.class).single()).isZero();
  }
}
