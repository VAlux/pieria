package dev.alvo.pieria.profile;

import dev.alvo.pieria.api.StubMemoryStore;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.usage.InferenceTier;
import dev.alvo.pieria.model.usage.TierUsage;
import dev.alvo.pieria.model.usage.UsageLine;
import dev.alvo.pieria.profile.ProfileStatsService.ModelSpendView;
import dev.alvo.pieria.profile.ProfileStatsService.SpendView;
import dev.alvo.pieria.profile.ProfileStatsService.TierSpendView;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProfileStatsServiceTests {

  @Test
  void spendIsPricedAtRecordTime() {
    StubMemoryStore store = new StubMemoryStore();
    Profile profile = store.getOrCreateProfile("p");
    ServedBy big = new ServedBy(Slot.BIG, SlotRole.PRIMARY, "main", "big-a");
    store.recordInferenceUsage(profile.id(),
      List.of(new UsageLine(InferenceTier.SYNTHESIS, big, new TierUsage(2, 1_000, 100), 6.0)));

    // No price configuration is consulted: the service is built without properties.
    SpendView spend = new ProfileStatsService(store, null).stats("p").spend();

    assertTrue(spend.costAvailable());
    assertEquals(6.0, spend.totalCost(), 1e-9);
    TierSpendView synthesis = spend.tiers().getFirst();
    assertEquals("synthesis", synthesis.tier());
    assertEquals(6.0, synthesis.cost(), 1e-9);
    assertEquals(1, synthesis.models().size());
    ModelSpendView model = synthesis.models().getFirst();
    assertEquals("primary", model.role());
    assertEquals("main", model.provider());
    assertEquals("big-a", model.model());
    assertEquals(2, model.calls());
  }

  @Test
  void unpricedSpendReportsNoCost() {
    StubMemoryStore store = new StubMemoryStore();
    Profile profile = store.getOrCreateProfile("p");
    store.recordInferenceUsage(profile.id(), List.of(new UsageLine(InferenceTier.EXTRACTION,
      new ServedBy(Slot.SMALL, SlotRole.PRIMARY, "main", "small-a"), new TierUsage(1, 10, 1), 0.0)));

    assertFalse(new ProfileStatsService(store, null).stats("p").spend().costAvailable());
  }

  @Test
  void noSpendRecordedMeansNoSpendPanel() {
    StubMemoryStore store = new StubMemoryStore();
    store.getOrCreateProfile("p");

    assertNull(new ProfileStatsService(store, null).stats("p").spend());
  }
}
