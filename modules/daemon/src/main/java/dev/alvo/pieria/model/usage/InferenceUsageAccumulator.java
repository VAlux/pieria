package dev.alvo.pieria.model.usage;

import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe accumulator for real inference token usage over one ingest or recall operation,
 * keyed by {@link InferenceTier}. Many virtual-thread workers add concurrently (ingestion fans
 * extraction/verify out across a virtual-thread-per-task executor), so each counter is a striped
 * {@link LongAdder}. The map structure is fixed at construction (one entry per tier) and never
 * mutated afterward, so concurrent {@link #add} and {@link #snapshot} are safe without locking.
 */
public final class InferenceUsageAccumulator {

  private final Map<InferenceTier, Counters> counters;
  private final Map<Slot, Set<ServedBy>> served;

  public InferenceUsageAccumulator() {
    EnumMap<InferenceTier, Counters> initial = new EnumMap<>(InferenceTier.class);
    for (InferenceTier tier : InferenceTier.values()) {
      initial.put(tier, new Counters());
    }
    this.counters = initial;
    EnumMap<Slot, Set<ServedBy>> members = new EnumMap<>(Slot.class);
    for (Slot slot : Slot.values()) {
      members.put(slot, new LinkedHashSet<>());
    }
    this.served = members;
  }

  /**
   * Note that {@code servedBy} answered a call of this operation.
   */
  public void recordServed(ServedBy servedBy) {
    Set<ServedBy> members = served.get(servedBy.slot());
    synchronized (members) {
      members.add(servedBy);
    }
  }

  /**
   * The members that answered calls of {@code slot}, in the order they first did.
   */
  public Set<ServedBy> servedBy(Slot slot) {
    Set<ServedBy> members = served.get(slot);
    synchronized (members) {
      return Collections.unmodifiableSet(new LinkedHashSet<>(members));
    }
  }

  /**
   * Add one model call's reported usage to {@code tier}.
   */
  public void add(InferenceTier tier, long promptTokens, long completionTokens, long calls) {
    Counters c = counters.get(tier);
    c.prompt.add(promptTokens);
    c.completion.add(completionTokens);
    c.calls.add(calls);
  }

  /**
   * An immutable per-tier snapshot of what has accumulated so far. Tiers with no recorded activity
   * are omitted so the snapshot carries only tiers actually used.
   */
  public Map<InferenceTier, TierUsage> snapshot() {
    EnumMap<InferenceTier, TierUsage> out = new EnumMap<>(InferenceTier.class);
    counters.forEach((tier, c) -> {
      long calls = c.calls.sum();
      long prompt = c.prompt.sum();
      long completion = c.completion.sum();
      if (calls != 0 || prompt != 0 || completion != 0) {
        out.put(tier, new TierUsage(calls, prompt, completion));
      }
    });
    return out;
  }

  private static final class Counters {
    private final LongAdder prompt = new LongAdder();
    private final LongAdder completion = new LongAdder();
    private final LongAdder calls = new LongAdder();
  }
}
