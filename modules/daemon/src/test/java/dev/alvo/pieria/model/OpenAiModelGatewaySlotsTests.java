package dev.alvo.pieria.model;

import com.openai.core.http.Headers;
import com.openai.errors.RateLimitException;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import dev.alvo.pieria.model.slots.ModelRoleOverride;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotMember;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.SlotSnapshot;
import dev.alvo.pieria.model.slots.TestSlots;
import dev.alvo.pieria.model.usage.InferenceTier;
import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The gateway calls every model through its slot: a fallback answers for a rate-limited primary, the
 * serving member is billed, the member's assignment supplies the reasoning effort, and structured
 * calls on one provider share that provider's limiter.
 */
class OpenAiModelGatewaySlotsTests {

  private static final String VERDICT = "{\"verdict\":\"drop\",\"content\":\"\",\"reason\":\"x\"}";

  /** One attempt per member, so each scripted failure is exactly one model call. */
  private static final PieriaProperties SINGLE_ATTEMPT = new PieriaProperties(null, null, null,
    new PieriaProperties.Model("extract-model", "synth-model", "embed", 1024, 4, null,
      new PieriaProperties.Model.Retry(1, 0, 0, 1.0, 0),
      new PieriaProperties.Model.Fallback(Duration.ofMinutes(5))),
    null, null, null);

  @Test
  void synthesisFallsBackOnRateLimit() {
    OpenAiModelGateway gateway = gatewayWithRateLimitedBigPrimary();

    assertThat(gateway.synthesizeRecall("q", List.<RecallCandidate>of())).isEqualTo("from fallback");
  }

  @Test
  void usageIsAttributedToServingMember() {
    OpenAiModelGateway gateway = gatewayWithRateLimitedBigPrimary();
    InferenceUsageAccumulator usage = new InferenceUsageAccumulator();

    try (var ignored = InferenceUsageSink.bind(usage)) {
      gateway.synthesizeRecall("q", List.<RecallCandidate>of());
    }

    assertThat(usage.lines()).singleElement().satisfies(line -> {
      assertThat(line.tier()).isEqualTo(InferenceTier.SYNTHESIS);
      assertThat(line.servedBy().role()).isEqualTo(SlotRole.FALLBACK);
      assertThat(line.servedBy().providerName()).isEqualTo("provider-p2");
      assertThat(line.servedBy().model()).isEqualTo("fallback-model");
    });
  }

  @Test
  void reasoningEffortComesFromAssignment() {
    ScriptedChatModel small = new ScriptedChatModel(() -> VERDICT);
    ModelSlots slots = TestSlots.slots(SINGLE_ATTEMPT);
    slots.install(new SlotSnapshot(Slot.SMALL, TestSlots.member(Slot.SMALL, SlotRole.PRIMARY,
      TestSlots.provider("p1", 4), new OllamaModelProviderAdapter(), "extract-model", "minimal", "",
      TestSlots.chat(small, "extract-model"), null), null));
    OpenAiModelGateway gateway = new OpenAiModelGateway(slots, SINGLE_ATTEMPT);

    gateway.verify("the user prefers dark roast coffee", "transcript");

    assertThat(((OpenAiChatOptions) small.lastOptions).getReasoningEffort()).isEqualTo("minimal");
  }

  @Test
  void structuredCallsShareTheProviderLimiter() throws Exception {
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maximum = new AtomicInteger();
    CountDownLatch firstEntered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Supplier<String> blocking = () -> {
      int now = active.incrementAndGet();
      maximum.accumulateAndGet(now, Math::max);
      firstEntered.countDown();
      try {
        release.await(5, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } finally {
        active.decrementAndGet();
      }
      return VERDICT;
    };
    ProviderConnection shared = TestSlots.provider("shared", 1);
    ModelSlots slots = TestSlots.slots(SINGLE_ATTEMPT);
    slots.install(new SlotSnapshot(Slot.SMALL,
      member(Slot.SMALL, SlotRole.PRIMARY, shared, "primary-model", new ScriptedChatModel(blocking)),
      member(Slot.SMALL, SlotRole.FALLBACK, shared, "fallback-model", new ScriptedChatModel(blocking))));
    OpenAiModelGateway gateway = new OpenAiModelGateway(slots, SINGLE_ATTEMPT);

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> onPrimary = executor.submit(() -> verifyAs(gateway, SlotRole.PRIMARY));
      assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
      Future<?> onFallback = executor.submit(() -> verifyAs(gateway, SlotRole.FALLBACK));
      Thread.sleep(200);
      assertThat(active.get()).as("the fallback waits for the primary's permit").isEqualTo(1);
      release.countDown();
      onPrimary.get(5, TimeUnit.SECONDS);
      onFallback.get(5, TimeUnit.SECONDS);
    }
    assertThat(maximum.get()).isEqualTo(1);
  }

  private static void verifyAs(OpenAiModelGateway gateway, SlotRole role) {
    try (var ignored = ModelRoleOverride.force(role)) {
      gateway.verify("the user prefers dark roast coffee", "transcript");
    }
  }

  private static OpenAiModelGateway gatewayWithRateLimitedBigPrimary() {
    ScriptedChatModel primary = new ScriptedChatModel(() -> {
      throw RateLimitException.builder().headers(Headers.builder().build()).build();
    });
    ScriptedChatModel fallback = new ScriptedChatModel(() -> "from fallback");
    ModelSlots slots = TestSlots.slots(SINGLE_ATTEMPT);
    slots.install(new SlotSnapshot(Slot.BIG,
      member(Slot.BIG, SlotRole.PRIMARY, TestSlots.provider("p1", 4), "primary-model", primary),
      member(Slot.BIG, SlotRole.FALLBACK, TestSlots.provider("p2", 4), "fallback-model", fallback)));
    return new OpenAiModelGateway(slots, SINGLE_ATTEMPT);
  }

  private static SlotMember member(Slot slot, SlotRole role, ProviderConnection provider, String model,
                                   ChatModel chatModel) {
    return TestSlots.member(slot, role, provider, new OllamaModelProviderAdapter(), model, "none", "",
      TestSlots.chat(chatModel, model), null);
  }

  /** Answers every call from {@code reply}, which may throw; remembers the last call's options. */
  private static final class ScriptedChatModel implements ChatModel {
    private final Supplier<String> reply;
    volatile ChatOptions lastOptions;

    ScriptedChatModel(Supplier<String> reply) {
      this.reply = reply;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
      lastOptions = prompt.getOptions();
      return new ChatResponse(List.of(new Generation(new AssistantMessage(reply.get()))));
    }

    @Override
    public ChatOptions getDefaultOptions() {
      return OpenAiChatOptions.builder().build();
    }
  }
}
