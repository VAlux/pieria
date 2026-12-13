package dev.alvo.pieria.model.usage;

import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit coverage for the inference-usage tier mapping, accumulator, and thread-bound sink. */
class InferenceUsageTests {

  private static final ServedBy PRIMARY = new ServedBy(Slot.BIG, SlotRole.PRIMARY, "main", "big-a");
  private static final ServedBy FALLBACK = new ServedBy(Slot.BIG, SlotRole.FALLBACK, "backup", "big-b");
  private static final ServedBy SMALL_PRIMARY = new ServedBy(Slot.SMALL, SlotRole.PRIMARY, "main", "small-a");
  private static final ServedBy EMBED = new ServedBy(Slot.EMBEDDING, SlotRole.PRIMARY, "main", "embed-a");

  @Test
  void linesKeepMembersApart() {
    InferenceUsageAccumulator acc = new InferenceUsageAccumulator();
    acc.add(InferenceTier.SYNTHESIS, PRIMARY, 100, 10, 1, 1.5);
    acc.add(InferenceTier.SYNTHESIS, FALLBACK, 200, 20, 1, 4.5);
    acc.add(InferenceTier.SYNTHESIS, PRIMARY, 100, 10, 1, 1.5);

    List<UsageLine> lines = acc.lines();
    assertEquals(2, lines.size());
    UsageLine primary = lines.get(0);
    assertEquals(PRIMARY, primary.servedBy());
    assertEquals(2, primary.usage().calls());
    assertEquals(200, primary.usage().promptTokens());
    assertEquals(3.0, primary.cost(), 1e-9);
    UsageLine fallback = lines.get(1);
    assertEquals(FALLBACK, fallback.servedBy());
    assertEquals(1, fallback.usage().calls());
    assertEquals(4.5, fallback.cost(), 1e-9);
    // The per-tier snapshot merges the members.
    assertEquals(3, acc.snapshot().get(InferenceTier.SYNTHESIS).calls());
    assertEquals(400, acc.snapshot().get(InferenceTier.SYNTHESIS).promptTokens());
  }


  @Test
  void forStageMapsEveryPipelineStageToItsTier() {
    for (String stage : new String[] {"extract", "extractDetail", "verify", "classify", "extractGraph", "analyzeQuery"}) {
      assertEquals(InferenceTier.EXTRACTION, InferenceTier.forStage(stage), stage);
    }
    assertEquals(InferenceTier.SYNTHESIS, InferenceTier.forStage("synthesizeRecall"));
    assertEquals(InferenceTier.SYNTHESIS, InferenceTier.forStage("judgeAnswer"));
    // Cluster synthesis runs on the big slot, so its usage is a synthesis line too.
    assertEquals(InferenceTier.SYNTHESIS, InferenceTier.forStage("synthesizeCluster"));
    assertEquals(InferenceTier.EMBEDDING, InferenceTier.forStage("embed"));
    // Unknown / null stages fall back to the structured-pipeline default.
    assertEquals(InferenceTier.EXTRACTION, InferenceTier.forStage("somethingNew"));
    assertEquals(InferenceTier.EXTRACTION, InferenceTier.forStage(null));
  }

  @Test
  void snapshotOmitsTiersWithNoActivity() {
    InferenceUsageAccumulator acc = new InferenceUsageAccumulator();
    acc.add(InferenceTier.SYNTHESIS, PRIMARY, 30, 12, 1, 0.0);

    Map<InferenceTier, TierUsage> snapshot = acc.snapshot();
    assertEquals(1, snapshot.size());
    TierUsage synthesis = snapshot.get(InferenceTier.SYNTHESIS);
    assertEquals(1, synthesis.calls());
    assertEquals(30, synthesis.promptTokens());
    assertEquals(12, synthesis.completionTokens());
    assertEquals(42, synthesis.totalTokens());
  }

  @Test
  void addAccumulatesConcurrentlyWithoutLosingUpdates() throws Exception {
    InferenceUsageAccumulator acc = new InferenceUsageAccumulator();
    int threads = 16;
    int perThread = 1_000;

    try (ExecutorService exec = Executors.newFixedThreadPool(threads)) {
      Future<?>[] futures = new Future<?>[threads];
      for (int t = 0; t < threads; t++) {
        futures[t] = exec.submit(() -> {
          for (int i = 0; i < perThread; i++) {
            acc.add(InferenceTier.EXTRACTION, SMALL_PRIMARY, 2, 1, 1, 0.0);
          }
        });
      }
      for (Future<?> f : futures) {
        f.get();
      }
    }

    TierUsage extraction = acc.snapshot().get(InferenceTier.EXTRACTION);
    long expectedCalls = (long) threads * perThread;
    assertEquals(expectedCalls, extraction.calls());
    assertEquals(expectedCalls * 2, extraction.promptTokens());
    assertEquals(expectedCalls, extraction.completionTokens());
  }

  @Test
  void sinkRoutesWritesToTheBoundAccumulatorAndRestoresOnClose() {
    InferenceUsageAccumulator acc = new InferenceUsageAccumulator();

    // Nothing bound: current() is the shared no-op sink, not our accumulator.
    assertFalse(acc == InferenceUsageSink.current());

    try (InferenceUsageSink.Binding ignored = InferenceUsageSink.bind(acc)) {
      assertSame(acc, InferenceUsageSink.current());
      InferenceUsageSink.current().add(InferenceTier.EMBEDDING, EMBED, 5, 0, 1, 0.0);
    }

    // Binding restored (back to the no-op) once the scope closes.
    assertFalse(acc == InferenceUsageSink.current());
    assertEquals(5, acc.snapshot().get(InferenceTier.EMBEDDING).promptTokens());
  }

  @Test
  void sinkBindingsNestAndRestorePrevious() {
    InferenceUsageAccumulator outer = new InferenceUsageAccumulator();
    InferenceUsageAccumulator inner = new InferenceUsageAccumulator();

    try (InferenceUsageSink.Binding ignoredOuter = InferenceUsageSink.bind(outer)) {
      assertSame(outer, InferenceUsageSink.current());
      try (InferenceUsageSink.Binding ignoredInner = InferenceUsageSink.bind(inner)) {
        assertSame(inner, InferenceUsageSink.current());
      }
      // Inner scope closed: the outer binding is restored, not cleared.
      assertSame(outer, InferenceUsageSink.current());
    }
    assertTrue(outer.snapshot().isEmpty());
  }
}
