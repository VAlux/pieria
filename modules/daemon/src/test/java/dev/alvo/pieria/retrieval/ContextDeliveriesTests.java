package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.retrieval.ContextDeliveries.Window;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;
import dev.alvo.pieria.retrieval.ContextHandles.Scope;
import dev.alvo.pieria.retrieval.ContextRenderer.Packed;
import dev.alvo.pieria.retrieval.ContextRenderer.Unit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContextDeliveriesTests {
  private final Clock clock = mock(Clock.class);
  private final ContextDeliveries deliveries = new ContextDeliveries(clock);
  private final ContextRenderer renderer = new ContextRenderer(new ContextHandles(Clock.systemUTC()));

  @BeforeEach
  void setUp() {
    when(clock.instant()).thenReturn(Instant.EPOCH);
  }

  private static Unit unit(String id) {
    var snapshot = new TemporalSnapshot(Instant.EPOCH, Instant.EPOCH, 1, false);
    var scope = new Scope("root", "root", "work", false, snapshot, SourceFilter.NONE);
    return new Unit(new Reference(scope, id, List.of("r" + id), 0), "claim " + id, "own", null, "fts", false);
  }

  private static List<Unit> units(int from, int to) {
    return IntStream.range(from, to).mapToObj(i -> unit("m" + i)).toList();
  }

  private static Window window(String session) {
    return new Window("root", "api", null, session, null, "w1", SourceFilter.NONE, Set.of("root", "child"), null, null);
  }

  private Packed pack(List<Unit> units) {
    return renderer.pack(units, new TemporalContext(Instant.EPOCH, Instant.EPOCH, 1, List.of()), 16384);
  }

  private ContextResponse deliver(String session, List<Unit> units) {
    return deliveries.deliver(window(session), units, this::pack);
  }

  private void see(String session, List<Unit> units) {
    deliveries.settle(deliver(session, units).deliveryId(), "root", "api", true);
  }

  @Test
  void simultaneousCallersNeverShareAUnit() throws Exception {
    int callers = 8;
    var barrier = new CyclicBarrier(callers);
    // Every caller packs before any of them claims, which is the worst case.
    Function<List<Unit>, Packed> pack = new Function<>() {
      private final ThreadLocal<Boolean> waited = ThreadLocal.withInitial(() -> false);

      @Override
      public Packed apply(List<Unit> units) {
        if (!waited.get()) {
          waited.set(true);
          try {
            barrier.await();
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        }
        return renderer.pack(units, new TemporalContext(Instant.EPOCH, Instant.EPOCH, 1, List.of()), 60);
      }
    };
    var all = units(0, 40);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Callable<ContextResponse> call = () -> deliveries.deliver(window("s"), all, pack);
      List<String> claims = new ArrayList<>();
      for (var future : executor.invokeAll(Collections.nCopies(callers, call))) {
        var answer = future.get();
        assertThat(answer.deliveryId()).isNotNull();
        answer.text().lines().filter(line -> line.contains("claim ")).forEach(line -> claims.add(line.replaceAll(".*claim ", "")));
      }
      assertThat(claims).hasSizeGreaterThanOrEqualTo(callers).doesNotHaveDuplicates();
    }
  }

  @Test
  void aBudgetErrorClaimsNothing() {
    assertThatThrownBy(() -> deliveries.deliver(window("s"), units(0, 1), _ -> { throw ContextException.budget(9, null); }))
      .isInstanceOf(ContextException.class);
    assertThat(deliver("s", units(0, 1)).pieces()).hasSize(1);
  }

  @Test
  void anIdleWindowIsForgottenAfterADay() {
    see("s", units(0, 1));
    when(clock.instant()).thenReturn(Instant.EPOCH.plus(ContextDeliveries.IDLE).minusSeconds(1));
    assertThat(deliver("s", units(0, 1)).deliveryStatus()).isEqualTo("all_seen");
    when(clock.instant()).thenReturn(Instant.EPOCH.plus(ContextDeliveries.IDLE.multipliedBy(2)));
    assertThat(deliver("s", units(0, 1)).pieces()).hasSize(1);
  }

  @Test
  void theLeastRecentlyUsedWindowGoesFirst() {
    see("first", units(0, 1));
    see("second", units(0, 1));
    for (int i = 2; i < ContextDeliveries.MAX_PARTITIONS; i++) deliver("s" + i, units(0, 1));
    assertThat(deliver("first", units(0, 1)).deliveryStatus()).isEqualTo("all_seen");
    deliver("one more", units(0, 1));
    assertThat(deliver("first", units(0, 1)).deliveryStatus()).isEqualTo("all_seen");
    assertThat(deliver("second", units(0, 1)).pieces()).hasSize(1);
  }

  @Test
  void theLeastRecentlyMatchedUnitGoesFirst() {
    int step = 100;
    for (int i = 0; i < ContextDeliveries.MAX_ACKNOWLEDGED; i += step) see("s", units(i, i + step));
    assertThat(deliver("s", units(0, 1)).deliveryStatus()).isEqualTo("all_seen");
    see("s", units(5000, 5001));
    assertThat(deliver("s", units(0, 1)).deliveryStatus()).as("matched again just now").isEqualTo("all_seen");
    assertThat(deliver("s", units(1, 2)).pieces()).hasSize(1);
  }

  @Test
  void forgettingAMemoryDropsItFromSeenAndClaimedUnits() {
    see("s", units(0, 2));
    deliveries.memoryForgotten("m0");
    assertThat(deliver("s", units(0, 2)).text()).contains("claim m0").doesNotContain("claim m1");
    deliveries.memoryForgotten("m0");
    assertThat(deliver("s", units(0, 2)).pieces()).hasSize(1);
  }

  @Test
  void deletingAProfileDropsEveryWindowThatReadIt() {
    see("s", units(0, 1));
    var answer = deliver("other", units(0, 1));
    deliveries.profileDeleted("child");
    deliveries.settle(answer.deliveryId(), "root", "api", true);
    assertThat(deliver("s", units(0, 1)).pieces()).hasSize(1);
    assertThat(deliver("other", units(0, 1)).pieces()).hasSize(1);
  }

  @Test
  void aWindowResetWhileARequestRunsRecordsNothing() {
    var answer = deliveries.deliver(window("s"), units(0, 1), units -> {
      deliveries.reset("root", "api", "s");
      return pack(units);
    });
    assertThat(answer.pieces()).hasSize(1);
    assertThat(answer.deliveryId()).isNull();
    assertThat(deliver("s", units(0, 1)).pieces()).hasSize(1);
  }

  @Test
  void aRestartRepeatsEvidenceAndIgnoresOldReceipts() {
    see("s", units(0, 1));
    var answer = deliver("s", units(1, 2));
    var restarted = new ContextDeliveries(clock);
    restarted.settle(answer.deliveryId(), "root", "api", true);
    assertThat(restarted.deliver(window("s"), units(0, 2), this::pack).pieces()).hasSize(2);
  }

  @Test
  void aChangedCitationSourceOrValidityOffersOnlyThatUnit() {
    Unit plain = unit("m0");
    see("s", List.of(plain, unit("m1")));
    var citation = new Citation("doc", "pdf", "Contract", 3, "page 3", null, null);
    for (Unit changed : List.of(
      new Unit(plain.ref(), plain.body(), "own", citation, "fts", false),
      new Unit(plain.ref(), plain.body(), "feed", null, "fts", false),
      new Unit(plain.ref(), plain.body(), "own", null, "fts", false, List.of(), List.of(), "until May"))) {
      var again = deliver("s", List.of(changed, unit("m1")));
      assertThat(again.pieces()).hasSize(1);
      deliveries.settle(again.deliveryId(), "root", "api", true);
    }
    // The reason a unit was found is not part of what it says.
    assertThat(deliver("s", List.of(new Unit(plain.ref(), plain.body(), "own", null, "vector", false, List.of(), List.of(), "until May")))
      .deliveryStatus()).isEqualTo("all_seen");
  }
}
