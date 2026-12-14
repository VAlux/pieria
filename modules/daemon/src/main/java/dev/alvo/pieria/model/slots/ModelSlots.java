package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.ModelCallRetry;
import dev.alvo.pieria.model.ModelFailures;
import dev.alvo.pieria.model.StructuredCallLimiter;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Routes each model call to the member of its slot that should serve it, and moves a slot to its
 * fallback when the primary fails transiently.
 *
 * <p>A call runs on the primary under {@link ModelCallRetry}. When that still fails, the failure is
 * transient ({@link ModelFailures#isTransient}) and the slot has a fallback, the slot switches to the
 * fallback for a cooldown (the provider's {@code Retry-After}, else
 * {@code pieria.model.fallback.cooldown}, at most 24 hours) and the same call runs there. Calls
 * during the cooldown go straight to the fallback; the first call after it tries the primary again,
 * and its success returns the slot to the primary. Deterministic failures never switch. If the
 * fallback fails too, the call fails with {@link SlotExhaustedException}. Switch reasons, in the log
 * and in {@link #states()}, are {@link ModelFailures#summary}: the failure kind and HTTP status,
 * never the provider's text.
 *
 * <p>Each slot's snapshot and state live in one {@link AtomicReference}. A call reads the snapshot
 * once and finishes on it even if {@link #install} replaces it meanwhile; a state change belonging
 * to a replaced snapshot is dropped, so a save during a call cannot bring back the old state. The
 * state is in memory only: a restart starts every slot on its primary.
 */
@Component
public class ModelSlots {

  private static final Logger LOGGER = LoggerFactory.getLogger(ModelSlots.class);
  private static final Duration MAX_COOLDOWN = Duration.ofHours(24);

  private static final ModelCallRetry ONE_ATTEMPT =
    new ModelCallRetry(new PieriaProperties.Model.Retry(1, 0, 0, 1.0, 0));

  private final ModelCallRetry retry;
  private final Duration cooldown;
  private final Clock clock;
  private final Map<Slot, AtomicReference<Entry>> slots = new EnumMap<>(Slot.class);
  private final Map<String, ProviderLimiter> limiters = new ConcurrentHashMap<>();

  public ModelSlots(PieriaProperties properties, Clock clock) {
    PieriaProperties.Model model = properties.model();
    this.retry = new ModelCallRetry(model == null ? null : model.retry());
    this.cooldown = (model == null ? PieriaProperties.Model.Fallback.DEFAULT : model.fallback()).cooldown();
    this.clock = clock;
    for (Slot slot : Slot.values()) {
      slots.put(slot, new AtomicReference<>());
    }
  }

  /**
   * Make {@code snapshot} what its slot runs, starting it on its primary. Calls already running
   * finish on the snapshot they started with. A provider whose {@code maxConcurrentCalls} changed gets
   * a new limiter with the new bound.
   */
  public void install(SlotSnapshot snapshot) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(snapshot.primary(), "a slot always has a primary");
    refreshLimiter(snapshot.primary().provider());
    if (snapshot.fallback() != null) {
      refreshLimiter(snapshot.fallback().provider());
    }
    slots.get(snapshot.slot()).set(Entry.onPrimary(snapshot, clock.instant()));
  }

  /**
   * The snapshot {@code slot} runs.
   *
   * @throws IllegalStateException when nothing has been installed for the slot
   */
  public SlotSnapshot snapshot(Slot slot) {
    return entry(slot).snapshot();
  }

  /**
   * Run {@code call} on the member of {@code slot} that should serve it, falling back as described
   * on the class. {@code stage} names the pipeline stage for log lines.
   */
  public <T> T call(Slot slot, String stage, Function<SlotMember, T> call) {
    return route(slot, stage, call, retry, false);
  }

  /**
   * As {@link #call}, but each member gets exactly one attempt, for a caller whose own queue owns the
   * retry budget. A transient primary failure still moves the slot to its fallback.
   */
  public <T> T callOnce(Slot slot, String stage, Function<SlotMember, T> call) {
    return route(slot, stage, call, ONE_ATTEMPT, false);
  }

  /**
   * As {@link #call}, but every attempt runs inside the serving provider's concurrency limiter, so
   * retry backoff never holds a permit.
   */
  public <T> T callStructured(Slot slot, String stage, Function<SlotMember, T> call) {
    return route(slot, stage, call, retry, true);
  }

  /**
   * The state of every installed slot, in slot order.
   */
  public List<SlotState> states() {
    List<SlotState> states = new ArrayList<>();
    for (Slot slot : Slot.values()) {
      Entry entry = slots.get(slot).get();
      if (entry != null) {
        states.add(entry.toState());
      }
    }
    return states;
  }

  private <T> T route(Slot slot, String stage, Function<SlotMember, T> call, ModelCallRetry policy,
                       boolean structured) {
    AtomicReference<Entry> ref = slots.get(slot);
    Entry entry = entry(slot);
    SlotSnapshot snap = entry.snapshot();
    SlotRole forced = ModelRoleOverride.current();
    if (forced == SlotRole.FALLBACK && snap.fallback() == null) {
      throw new IllegalStateException(slot.wire() + " slot has no fallback");
    }
    SlotMember member;
    if (forced != null) {
      member = forced == SlotRole.PRIMARY ? snap.primary() : snap.fallback();
    } else {
      member = entry.coolingDownAt(clock.instant()) && snap.fallback() != null ? snap.fallback() : snap.primary();
    }

    T result;
    try {
      result = attempt(member, stage, call, policy, structured);
    } catch (RuntimeException primaryFailure) {
      if (forced != null || member != snap.primary() || snap.fallback() == null
        || !ModelFailures.isTransient(primaryFailure) || Thread.currentThread().isInterrupted()) {
        throw primaryFailure;
      }
      switchToFallback(ref, snap, primaryFailure);
      try {
        result = attempt(snap.fallback(), stage, call, policy, structured);
      } catch (RuntimeException fallbackFailure) {
        throw new SlotExhaustedException(slot, snap.primary().servedBy(), primaryFailure,
          snap.fallback().servedBy(), fallbackFailure);
      }
      recordServed(snap.fallback());
      return result;
    }
    recordServed(member);
    if (member == snap.primary()) {
      returnToPrimary(ref, snap);
    }
    return result;
  }

  private <T> T attempt(SlotMember member, String stage, Function<SlotMember, T> call, ModelCallRetry policy,
                        boolean structured) {
    if (!structured) {
      return policy.execute(stage, () -> call.apply(member));
    }
    StructuredCallLimiter limiter = limiterFor(member.provider());
    return policy.execute(stage, () -> limiter.execute(() -> call.apply(member)));
  }

  /**
   * Move the slot to its fallback after a transient primary failure. A burst of calls that were all
   * in flight on the primary fails one after another; only the first moves the slot. The others leave
   * it as it is, except that a later end of the cooldown extends it: {@code since} and the switch
   * reason stay those of the switch, and the cooldown is never shortened.
   */
  private void switchToFallback(AtomicReference<Entry> ref, SlotSnapshot snap, RuntimeException failure) {
    Instant now = clock.instant();
    Duration wait = ModelFailures.retryAfter(failure, clock).orElse(cooldown);
    if (wait.compareTo(MAX_COOLDOWN) > 0) {
      wait = MAX_COOLDOWN;
    }
    Instant until = now.plus(wait);
    String reason = ModelFailures.summary(failure);
    AtomicReference<Entry> before = new AtomicReference<>();
    boolean changed = update(ref, snap, current -> {
      before.set(current);
      if (current.coolingDownAt(now)) {
        return until.isAfter(current.cooldownUntil())
          ? new Entry(snap, SlotRole.FALLBACK, current.since(), until, current.lastSwitchReason())
          : current;
      }
      return new Entry(snap, SlotRole.FALLBACK, now, until, reason);
    });
    // Logged only when calls were going to the primary until now; extending a cooldown is not a switch.
    if (changed && !before.get().coolingDownAt(now)) {
      LOGGER.warn("model slot={} switched from primary {} to fallback {} until {}: {}", snap.slot().wire(),
        name(snap.primary()), name(snap.fallback()), until, reason);
    }
  }

  /**
   * Whether {@code slot} sends its calls to its fallback right now: it switched and the cooldown has
   * not run out on this router's clock. False when nothing is installed.
   */
  public boolean coolingDown(Slot slot) {
    Entry entry = slots.get(slot).get();
    return entry != null && entry.coolingDownAt(clock.instant());
  }

  private void returnToPrimary(AtomicReference<Entry> ref, SlotSnapshot snap) {
    Instant now = clock.instant();
    boolean returned = update(ref, snap, current ->
      current.serving() == SlotRole.FALLBACK && !current.coolingDownAt(now)
        ? new Entry(snap, SlotRole.PRIMARY, now, null, current.lastSwitchReason())
        : current);
    if (returned) {
      LOGGER.warn("model slot={} returned to primary {} from fallback {}", snap.slot().wire(),
        name(snap.primary()), name(snap.fallback()));
    }
  }

  /**
   * Apply {@code change} to the slot's entry while it still belongs to {@code snap}; true when the
   * entry changed.
   */
  private static boolean update(AtomicReference<Entry> ref, SlotSnapshot snap, UnaryOperator<Entry> change) {
    while (true) {
      Entry current = ref.get();
      if (current == null || current.snapshot() != snap) {
        return false;
      }
      Entry next = change.apply(current);
      if (next == current) {
        return false;
      }
      if (ref.compareAndSet(current, next)) {
        return true;
      }
    }
  }

  private Entry entry(Slot slot) {
    Entry entry = slots.get(slot).get();
    if (entry == null) {
      throw new IllegalStateException(slot.wire() + " slot has no model installed");
    }
    return entry;
  }

  private static void recordServed(SlotMember member) {
    InferenceUsageSink.current().recordServed(member.servedBy());
  }

  private StructuredCallLimiter limiterFor(ProviderConnection provider) {
    return limiters.computeIfAbsent(provider.id(), id -> ProviderLimiter.of(provider)).limiter();
  }

  private void refreshLimiter(ProviderConnection provider) {
    limiters.compute(provider.id(), (id, current) ->
      current != null && current.maxConcurrentCalls() == provider.maxConcurrentCalls()
        ? current
        : ProviderLimiter.of(provider));
  }

  private static String name(SlotMember member) {
    return member.servedBy().providerName() + "/" + member.servedBy().model();
  }

  private record ProviderLimiter(int maxConcurrentCalls, StructuredCallLimiter limiter) {
    static ProviderLimiter of(ProviderConnection provider) {
      return new ProviderLimiter(provider.maxConcurrentCalls(),
        new StructuredCallLimiter(provider.maxConcurrentCalls()));
    }
  }

  private record Entry(SlotSnapshot snapshot, SlotRole serving, Instant since, Instant cooldownUntil,
                       String lastSwitchReason) {

    static Entry onPrimary(SlotSnapshot snapshot, Instant now) {
      return new Entry(snapshot, SlotRole.PRIMARY, now, null, null);
    }

    boolean coolingDownAt(Instant now) {
      return serving == SlotRole.FALLBACK && cooldownUntil != null && now.isBefore(cooldownUntil);
    }

    SlotState toState() {
      return new SlotState(snapshot.slot(), snapshot.primary().servedBy(),
        snapshot.fallback() == null ? null : snapshot.fallback().servedBy(), serving, since, cooldownUntil,
        lastSwitchReason);
    }
  }
}
