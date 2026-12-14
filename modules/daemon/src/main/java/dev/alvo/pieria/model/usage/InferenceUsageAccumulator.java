package dev.alvo.pieria.model.usage;

import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe accumulator for real inference token usage over one ingest or recall operation,
 * keyed by {@link InferenceTier} and the serving member. Many virtual-thread workers add concurrently (ingestion fans
 * extraction/verify out across a virtual-thread-per-task executor), so each counter is a striped
 * {@link LongAdder}. Lines are created on first use in a concurrent map, so {@link #add},
 * {@link #snapshot} and {@link #lines} need no lock. The members that served each slot are kept in
 * insertion order, so {@link #recordServed} and {@link #servedBy} lock that slot's set.
 */
public final class InferenceUsageAccumulator {

  private final Map<LineKey, Counters> counters = new ConcurrentHashMap<>();
  private final Map<Slot, Set<ServedBy>> served;

  public InferenceUsageAccumulator() {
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
   * Add one model call's reported usage to {@code tier}, under the member that served it, with the
   * cost already priced for this call.
   */
  public void add(InferenceTier tier, ServedBy servedBy, long promptTokens, long completionTokens,
                  long calls, double cost) {
    Counters c = counters.computeIfAbsent(new LineKey(tier, servedBy), _ -> new Counters());
    c.prompt.add(promptTokens);
    c.completion.add(completionTokens);
    c.calls.add(calls);
    c.cost.add(cost);
  }

  /**
   * An immutable per-tier snapshot of what has accumulated so far, members merged. Tiers with no
   * recorded activity are omitted so the snapshot carries only tiers actually used.
   */
  public Map<InferenceTier, TierUsage> snapshot() {
    EnumMap<InferenceTier, long[]> sums = new EnumMap<>(InferenceTier.class);
    counters.forEach((key, c) -> {
      long[] sum = sums.computeIfAbsent(key.tier(), _ -> new long[3]);
      sum[0] += c.calls.sum();
      sum[1] += c.prompt.sum();
      sum[2] += c.completion.sum();
    });
    EnumMap<InferenceTier, TierUsage> out = new EnumMap<>(InferenceTier.class);
    sums.forEach((tier, sum) -> {
      if (sum[0] != 0 || sum[1] != 0 || sum[2] != 0) {
        out.put(tier, new TierUsage(sum[0], sum[1], sum[2]));
      }
    });
    return out;
  }

  /**
   * What has accumulated so far, one line per tier and serving member, in tier order.
   */
  public List<UsageLine> lines() {
    List<UsageLine> out = new ArrayList<>();
    counters.forEach((key, c) -> {
      long calls = c.calls.sum();
      long prompt = c.prompt.sum();
      long completion = c.completion.sum();
      if (calls != 0 || prompt != 0 || completion != 0) {
        out.add(new UsageLine(key.tier(), key.servedBy(), new TierUsage(calls, prompt, completion), c.cost.sum()));
      }
    });
    out.sort(java.util.Comparator.comparing((UsageLine l) -> l.tier())
      .thenComparing(l -> l.servedBy().role())
      .thenComparing(l -> l.servedBy().providerName())
      .thenComparing(l -> l.servedBy().model()));
    return out;
  }

  private record LineKey(InferenceTier tier, ServedBy servedBy) {
  }

  private static final class Counters {
    private final LongAdder prompt = new LongAdder();
    private final LongAdder completion = new LongAdder();
    private final LongAdder calls = new LongAdder();
    private final DoubleAdder cost = new DoubleAdder();
  }
}
