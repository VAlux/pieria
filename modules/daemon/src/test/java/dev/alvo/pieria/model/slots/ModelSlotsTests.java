package dev.alvo.pieria.model.slots;

import com.openai.core.http.Headers;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.NotFoundException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The slot router's fallback state machine, driven through its public surface with scripted fake
 * chat models and a hand-moved clock. Retry is a single attempt so each scripted failure is exactly
 * one model call.
 */
class ModelSlotsTests {

  private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
  private static final Headers NO_HEADERS = Headers.builder().build();
  private static final Function<SlotMember, String> ASK = m -> m.chat().prompt().user("q").call().content();

  private final MutableClock clock = new MutableClock(T0);
  private final ModelSlots slots = new ModelSlots(properties(), clock);
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void shutdown() {
    executor.shutdownNow();
  }

  @Test
  void nothingInstalledHasNoStates() {
    assertThat(slots.states()).isEmpty();
  }

  @Test
  void transientPrimaryFailureCompletesOnFallback() {
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw rateLimited("30");
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> "from fallback");
    slots.install(snapshot(Slot.SMALL, primary, fallback));

    assertThat(slots.call(Slot.SMALL, "extract", ASK)).isEqualTo("from fallback");

    assertThat(slots.states()).singleElement().satisfies(state -> {
      assertThat(state.slot()).isEqualTo(Slot.SMALL);
      assertThat(state.serving()).isEqualTo(SlotRole.FALLBACK);
      assertThat(state.since()).isEqualTo(T0);
      assertThat(state.cooldownUntil()).isEqualTo(T0.plusSeconds(30));
      assertThat(state.lastSwitchReason()).isEqualTo("rate limited (HTTP 429)");
      assertThat(state.primary().model()).isEqualTo("primary-model");
      assertThat(state.fallback().model()).isEqualTo("fallback-model");
    });
  }

  @Test
  void noRetryAfterUsesTheConfiguredCooldown() {
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw InternalServerException.builder().statusCode(503).headers(NO_HEADERS).build();
    });
    slots.install(snapshot(Slot.SMALL, primary, new ScriptedChatModel(() -> "ok")));

    slots.call(Slot.SMALL, "extract", ASK);

    assertThat(slots.states().getFirst().cooldownUntil()).isEqualTo(T0.plus(Duration.ofMinutes(5)));
  }

  @Test
  void staysOnFallbackDuringCooldownAndReturnsAfter() {
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw rateLimited("30");
    }, () -> "primary is back");
    ScriptedChatModel fallback = new ScriptedChatModel(() -> "from fallback");
    slots.install(snapshot(Slot.SMALL, primary, fallback));

    slots.call(Slot.SMALL, "extract", ASK);
    clock.advance(Duration.ofSeconds(10));
    assertThat(slots.call(Slot.SMALL, "extract", ASK)).isEqualTo("from fallback");
    assertThat(primary.calls()).isEqualTo(1);

    clock.advance(Duration.ofSeconds(21));
    assertThat(slots.call(Slot.SMALL, "extract", ASK)).isEqualTo("primary is back");
    assertThat(primary.calls()).isEqualTo(2);
    assertThat(fallback.calls()).isEqualTo(2);
    assertThat(slots.states().getFirst().serving()).isEqualTo(SlotRole.PRIMARY);
    assertThat(slots.states().getFirst().cooldownUntil()).isNull();
  }

  @Test
  void aBurstOfTransientFailuresSwitchesOnceAndNeverShortensTheCooldown() throws Exception {
    int burst = 3;
    CountDownLatch allEntered = new CountDownLatch(burst);
    List<CountDownLatch> gates = List.of(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
    // Each in-flight primary call fails in turn, one second apart: a 429 asking for 30s, a 429 asking
    // for 10s (would end earlier), then a 503 asking for 60s (ends later).
    List<Supplier<RuntimeException>> failures = List.of(() -> rateLimited("30"), () -> rateLimited("10"),
      () -> InternalServerException.builder().statusCode(503)
        .headers(Headers.builder().put("retry-after", "60").build()).build());
    AtomicInteger entered = new AtomicInteger();
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      int index = entered.getAndIncrement();
      allEntered.countDown();
      await(allEntered);
      await(gates.get(index));
      throw failures.get(index).get();
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> "from fallback");
    slots.install(snapshot(Slot.SMALL, primary, fallback));

    ch.qos.logback.classic.Logger logger =
      (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ModelSlots.class);
    var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      List<CompletableFuture<String>> calls = new ArrayList<>();
      for (int i = 0; i < burst; i++) {
        calls.add(CompletableFuture.supplyAsync(() -> slots.call(Slot.SMALL, "extract", ASK), executor));
      }
      await(allEntered);
      for (int i = 0; i < burst; i++) {
        clock.advance(Duration.ofSeconds(1));
        gates.get(i).countDown();
        // The released call finishes on the fallback before the next one fails.
        for (int wait = 0; fallback.calls() < i + 1 && wait < 500; wait++) {
          sleep(10);
        }
        assertThat(fallback.calls()).isEqualTo(i + 1);
      }
      for (CompletableFuture<String> call : calls) {
        assertThat(call.get(10, TimeUnit.SECONDS)).isEqualTo("from fallback");
      }
    } finally {
      logger.detachAppender(appender);
    }

    assertThat(appender.list).filteredOn(e -> e.getFormattedMessage().contains("switched")).hasSize(1);
    assertThat(slots.states().getFirst()).satisfies(state -> {
      assertThat(state.serving()).isEqualTo(SlotRole.FALLBACK);
      assertThat(state.since()).isEqualTo(T0.plusSeconds(1));
      assertThat(state.cooldownUntil()).isEqualTo(T0.plusSeconds(3 + 60));
      assertThat(state.lastSwitchReason()).isEqualTo("rate limited (HTTP 429)");
    });
  }

  @Test
  void deterministicFailureNeverSwitches() {
    List<RuntimeException> failures = List.of(
      UnauthorizedException.builder().headers(NO_HEADERS).build(),
      NotFoundException.builder().headers(NO_HEADERS).build(),
      BadRequestException.builder().headers(NO_HEADERS).build());

    for (RuntimeException failure : failures) {
      ScriptedChatModel primary = new ScriptedChatModel(() -> {
        throw failure;
      });
      ScriptedChatModel fallback = new ScriptedChatModel(() -> "from fallback");
      slots.install(snapshot(Slot.SMALL, primary, fallback));

      assertThatThrownBy(() -> slots.call(Slot.SMALL, "extract", ASK)).isSameAs(failure);
      assertThat(fallback.calls()).as(failure.getClass().getSimpleName()).isZero();
      assertThat(slots.states().getFirst().serving()).isEqualTo(SlotRole.PRIMARY);
    }
  }

  @Test
  void noFallbackRethrowsAsToday() {
    RateLimitException limited = rateLimited("30");
    slots.install(new SlotSnapshot(Slot.SMALL, member(Slot.SMALL, SlotRole.PRIMARY, provider("p1", 4),
      "primary-model", new ScriptedChatModel(() -> {
        throw limited;
      })), null));

    assertThatThrownBy(() -> slots.call(Slot.SMALL, "extract", ASK)).isSameAs(limited);
    assertThat(slots.states().getFirst().serving()).isEqualTo(SlotRole.PRIMARY);
  }

  @Test
  void bothFailNamesBoth() {
    ProviderConnection shared = provider("p1", 4);
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw rateLimited("30");
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> {
      throw rateLimited("30");
    });
    slots.install(new SlotSnapshot(Slot.BIG,
      member(Slot.BIG, SlotRole.PRIMARY, shared, "primary-model", primary),
      member(Slot.BIG, SlotRole.FALLBACK, shared, "fallback-model", fallback)));

    assertThatThrownBy(() -> slots.call(Slot.BIG, "synthesize", ASK))
      .isInstanceOf(SlotExhaustedException.class)
      .hasCauseInstanceOf(RateLimitException.class)
      .hasMessageStartingWith("big slot: primary provider-p1/primary-model failed (rate limited (HTTP 429))")
      .hasMessageContaining("; fallback provider-p1/fallback-model failed (rate limited (HTTP 429))")
      .hasMessageNotContaining(shared.baseUrl())
      .hasMessageNotContaining(shared.apiKey());
    assertThat(primary.calls()).isEqualTo(1);
    assertThat(fallback.calls()).isEqualTo(1);
  }

  @Test
  void forcedFallbackDoesNotUsePrimary() {
    RateLimitException limited = rateLimited("30");
    ScriptedChatModel primary = new ScriptedChatModel(() -> "from primary");
    ScriptedChatModel fallback = new ScriptedChatModel(() -> {
      throw limited;
    });
    slots.install(snapshot(Slot.SMALL, primary, fallback));

    try (ModelRoleOverride.Binding ignored = ModelRoleOverride.force(SlotRole.FALLBACK)) {
      assertThatThrownBy(() -> slots.call(Slot.SMALL, "extract", ASK)).isSameAs(limited);
    }
    assertThat(primary.calls()).isZero();
    assertThat(ModelRoleOverride.current()).isNull();
  }

  @Test
  void forcedPrimaryDoesNotUseFallback() {
    RateLimitException limited = rateLimited("30");
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw limited;
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> "from fallback");
    slots.install(snapshot(Slot.SMALL, primary, fallback));

    try (ModelRoleOverride.Binding ignored = ModelRoleOverride.force(SlotRole.PRIMARY)) {
      assertThatThrownBy(() -> slots.call(Slot.SMALL, "extract", ASK)).isSameAs(limited);
    }
    assertThat(fallback.calls()).isZero();
    assertThat(slots.states().getFirst().serving()).isEqualTo(SlotRole.PRIMARY);
  }

  @Test
  void forcedFallbackWithoutFallbackFails() {
    slots.install(new SlotSnapshot(Slot.SMALL, member(Slot.SMALL, SlotRole.PRIMARY, provider("p1", 4),
      "primary-model", new ScriptedChatModel(() -> "from primary")), null));

    try (ModelRoleOverride.Binding ignored = ModelRoleOverride.force(SlotRole.FALLBACK)) {
      assertThatThrownBy(() -> slots.call(Slot.SMALL, "extract", ASK))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("small");
    }
  }

  @Test
  void installResetsFallbackStateAndInFlightCallsFinishOnOldSnapshot() throws Exception {
    CountDownLatch inFallback = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw rateLimited("30");
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> {
      inFallback.countDown();
      await(release);
      return "old fallback";
    });
    slots.install(snapshot(Slot.SMALL, primary, fallback));

    CompletableFuture<String> callA = CompletableFuture.supplyAsync(() -> slots.call(Slot.SMALL, "extract", ASK),
      executor);
    assertThat(inFallback.await(5, TimeUnit.SECONDS)).isTrue();

    SlotSnapshot replacement = new SlotSnapshot(Slot.SMALL,
      member(Slot.SMALL, SlotRole.PRIMARY, provider("p2", 4), "new-primary", new ScriptedChatModel(() -> "new")),
      null);
    slots.install(replacement);
    release.countDown();

    assertThat(callA.get(5, TimeUnit.SECONDS)).isEqualTo("old fallback");
    assertThat(slots.snapshot(Slot.SMALL)).isSameAs(replacement);
    assertThat(slots.states()).singleElement().satisfies(state -> {
      assertThat(state.serving()).isEqualTo(SlotRole.PRIMARY);
      assertThat(state.primary().model()).isEqualTo("new-primary");
      assertThat(state.fallback()).isNull();
      assertThat(state.cooldownUntil()).isNull();
    });
  }

  @Test
  void aSwitchDecidedAfterAnInstallLeavesTheNewSnapshotOnItsPrimary() throws Exception {
    CountDownLatch inPrimary = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      inPrimary.countDown();
      await(release);
      throw rateLimited("30");
    });
    slots.install(snapshot(Slot.SMALL, primary, new ScriptedChatModel(() -> "old fallback")));

    CompletableFuture<String> callA = CompletableFuture.supplyAsync(() -> slots.call(Slot.SMALL, "extract", ASK),
      executor);
    assertThat(inPrimary.await(5, TimeUnit.SECONDS)).isTrue();
    ScriptedChatModel newFallback = new ScriptedChatModel(() -> "new fallback");
    slots.install(new SlotSnapshot(Slot.SMALL,
      member(Slot.SMALL, SlotRole.PRIMARY, provider("p2", 4), "new-primary", new ScriptedChatModel(() -> "new")),
      member(Slot.SMALL, SlotRole.FALLBACK, provider("p3", 4), "new-fallback", newFallback)));
    release.countDown();

    assertThat(callA.get(5, TimeUnit.SECONDS)).isEqualTo("old fallback");
    assertThat(slots.states().getFirst().serving()).isEqualTo(SlotRole.PRIMARY);
    assertThat(slots.states().getFirst().cooldownUntil()).isNull();
    assertThat(slots.call(Slot.SMALL, "extract", ASK)).isEqualTo("new");
    assertThat(newFallback.calls()).isZero();
  }

  @Test
  void servedMemberIsRecorded() {
    slots.install(snapshot(Slot.SMALL, new ScriptedChatModel(() -> {
      throw rateLimited("30");
    }), new ScriptedChatModel(() -> "from fallback")));
    InferenceUsageAccumulator accumulator = new InferenceUsageAccumulator();

    try (InferenceUsageSink.Binding ignored = InferenceUsageSink.bind(accumulator)) {
      slots.call(Slot.SMALL, "extract", ASK);
    }

    assertThat(accumulator.servedBy(Slot.SMALL))
      .containsExactly(new ServedBy(Slot.SMALL, SlotRole.FALLBACK, "provider-p2", "fallback-model"));
    assertThat(accumulator.servedBy(Slot.BIG)).isEmpty();
  }

  @Test
  void retryAfterCappedAt24h() {
    slots.install(snapshot(Slot.SMALL, new ScriptedChatModel(() -> {
      throw rateLimited("172800");
    }), new ScriptedChatModel(() -> "from fallback")));

    slots.call(Slot.SMALL, "extract", ASK);

    assertThat(slots.states().getFirst().cooldownUntil()).isEqualTo(T0.plus(Duration.ofHours(24)));
  }

  @Test
  void callOnceGivesEachMemberOneAttemptAndStillFallsBack() {
    ModelSlots retrying = new ModelSlots(new PieriaProperties(null, null,
      new PieriaProperties.Model(null,
        new PieriaProperties.Model.Retry(3, 0, 0, 1.0, 0), null),
      null, null, null), clock);
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw InternalServerException.builder().statusCode(503).headers(NO_HEADERS).build();
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> {
      throw InternalServerException.builder().statusCode(503).headers(NO_HEADERS).build();
    });
    retrying.install(snapshot(Slot.BIG, primary, fallback));

    assertThatThrownBy(() -> retrying.callOnce(Slot.BIG, "synthesizeWiki", ASK))
      .isInstanceOf(SlotExhaustedException.class);
    assertThat(primary.calls()).isEqualTo(1);
    assertThat(fallback.calls()).isEqualTo(1);
    assertThat(retrying.states().getFirst().serving()).isEqualTo(SlotRole.FALLBACK);

    assertThatThrownBy(() -> retrying.call(Slot.BIG, "synthesizeRecall", ASK));
    assertThat(fallback.calls()).as("call keeps the configured attempts").isEqualTo(4);
  }

  @Test
  void callStructuredBoundsConcurrencyPerProviderAndAReinstallChangesTheBound() throws Exception {
    AtomicInteger inFlight = new AtomicInteger();
    AtomicInteger maxSeen = new AtomicInteger();
    ScriptedChatModel serial = new ScriptedChatModel(() -> {
      maxSeen.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
      sleep(30);
      inFlight.decrementAndGet();
      return "ok";
    });
    slots.install(new SlotSnapshot(Slot.SMALL,
      member(Slot.SMALL, SlotRole.PRIMARY, provider("p1", 1), "primary-model", serial), null));

    runConcurrently(3);
    assertThat(maxSeen.get()).isEqualTo(1);

    // Three calls that each wait for all three to be inside: only possible with three permits.
    CountDownLatch allInside = new CountDownLatch(3);
    ScriptedChatModel together = new ScriptedChatModel(() -> {
      allInside.countDown();
      await(allInside);
      return "ok";
    });
    slots.install(new SlotSnapshot(Slot.SMALL,
      member(Slot.SMALL, SlotRole.PRIMARY, provider("p1", 3), "primary-model", together), null));

    runConcurrently(3);
    assertThat(allInside.getCount()).isZero();
  }

  private void runConcurrently(int calls) throws Exception {
    List<CompletableFuture<String>> futures = new ArrayList<>();
    for (int i = 0; i < calls; i++) {
      futures.add(CompletableFuture.supplyAsync(() -> slots.callStructured(Slot.SMALL, "extract", ASK), executor));
    }
    for (CompletableFuture<String> future : futures) {
      assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo("ok");
    }
  }

  private static PieriaProperties properties() {
    return new PieriaProperties(null, null,
      new PieriaProperties.Model(null,
        new PieriaProperties.Model.Retry(1, 0, 0, 1.0, 0),
        new PieriaProperties.Model.Fallback(Duration.ofMinutes(5))),
      null, null, null);
  }

  private static RateLimitException rateLimited(String retryAfter) {
    return RateLimitException.builder().headers(Headers.builder().put("retry-after", retryAfter).build()).build();
  }

  private static ProviderConnection provider(String id, int maxConcurrentCalls) {
    return new ProviderConnection(id, "provider-" + id, ProviderDialect.OPENAI, "http://" + id + ".invalid:11434",
      "secret-key-" + id, "2024-10-21", maxConcurrentCalls);
  }

  private static SlotSnapshot snapshot(Slot slot, ChatModel primary, ChatModel fallback) {
    return new SlotSnapshot(slot,
      member(slot, SlotRole.PRIMARY, provider("p1", 4), "primary-model", primary),
      member(slot, SlotRole.FALLBACK, provider("p2", 4), "fallback-model", fallback));
  }

  private static SlotMember member(Slot slot, SlotRole role, ProviderConnection provider, String model,
                                   ChatModel chatModel) {
    ChatClient chat = ChatClient.builder(chatModel).defaultOptions(OpenAiChatOptions.builder().model(model)).build();
    return new SlotMember(new ServedBy(slot, role, provider.name(), model),
      new ModelAssignment(slot, role, provider.id(), model, "none", "", 0.0, 0.0, null),
      provider, new OllamaModelProviderAdapter(), chat, chat, null);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch timed out");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /**
   * Answers each call with the next scripted outcome; the last outcome repeats. An outcome either
   * returns the reply text or throws.
   */
  private static final class ScriptedChatModel implements ChatModel {
    private final List<Supplier<String>> script;
    private final AtomicInteger calls = new AtomicInteger();

    @SafeVarargs
    ScriptedChatModel(Supplier<String>... script) {
      this.script = List.of(script);
    }

    int calls() {
      return calls.get();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
      int index = calls.getAndIncrement();
      String content = script.get(Math.min(index, script.size() - 1)).get();
      return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }

    @Override
    public ChatOptions getDefaultOptions() {
      return OpenAiChatOptions.builder().build();
    }
  }

  private static final class MutableClock extends Clock {
    private final AtomicReference<Instant> now;

    MutableClock(Instant start) {
      this.now = new AtomicReference<>(start);
    }

    void advance(Duration duration) {
      now.updateAndGet(instant -> instant.plus(duration));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.get();
    }
  }
}
