package dev.alvo.pieria.status;

import com.openai.core.http.Headers;
import com.openai.errors.InternalServerException;
import dev.alvo.pieria.config.AppDataPathResolver;
import dev.alvo.pieria.config.AppDataProperties;
import dev.alvo.pieria.config.FirstRunProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.StorageProperties;
import dev.alvo.pieria.daemon.DaemonSupervisor;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.ProviderProbeService;
import dev.alvo.pieria.model.slots.InMemoryProviderRepository;
import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ModelSlotRegistry;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.ModelSlotsService;
import dev.alvo.pieria.model.slots.ModelSlotsService.SlotOverview;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.TestRegistry;
import dev.alvo.pieria.setup.BootstrapService;
import dev.alvo.pieria.api.StubMemoryStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The slot view the status carries, with the router driven onto a fallback and a hand-moved clock.
 */
class StatusServiceTests {

  private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");

  @TempDir
  Path root;

  private final MutableClock clock = new MutableClock(T0);
  private final ModelSlots slots = new ModelSlots(new PieriaProperties(null, null, null, null, null, null), clock);
  private ModelSlotRegistry registry;
  private StatusService status;

  @BeforeEach
  void setUp() {
    registry = TestRegistry.with(slots, "http://127.0.0.1:11434", ProviderDialect.OPENAI, "embed", 1024);
    PieriaProperties pieria = new PieriaProperties(new PieriaProperties.Daemon("127.0.0.1", 8077),
      new PieriaProperties.Db(root.resolve("db").resolve("pieria.db").toString()), new PieriaProperties.Model(null, null, null),
      null, null, null);
    AppDataPathResolver resolver = new AppDataPathResolver(
      new AppDataProperties(root.toString(), root.resolve("db").toString(), root.resolve("config").toString(),
        root.resolve("logs").toString(), root.resolve("run").toString()),
      pieria);
    BootstrapService setup = new BootstrapService(resolver,
      new FirstRunProperties(true, false, FirstRunProperties.ModelPullPolicy.NEVER),
      new StorageProperties("sqlite"), pieria, new FakeModelGateway(), slots);
    setup.initialize();
    ModelSlotsService models = new ModelSlotsService(registry, slots,
      new ProviderProbeService(new InMemoryProviderRepository()), clock);
    status = new StatusService(setup, new StorageProperties("sqlite"), pieria, new StubMemoryStore(),
      new MockEnvironment(), new DaemonSupervisor(), models, new dev.alvo.pieria.config.DockerMode(false));
  }

  @Test
  void statusNamesEachSlotsProvidersAndModels() {
    var view = status.status();

    assertThat(view.slots()).extracting(SlotOverview::slot).containsExactly(Slot.SMALL, Slot.BIG, Slot.EMBEDDING);
    SlotOverview small = view.slots().getFirst();
    assertThat(small.primary().providerName()).isEqualTo("test-provider");
    assertThat(small.primary().assignment().model()).isEqualTo("small");
    assertThat(small.fallback()).isNull();
    assertThat(small.serving()).isEqualTo(SlotRole.PRIMARY);
    assertThat(view.slots().get(2).primary().assignment().embeddingDimension()).isEqualTo(1024);
  }

  @Test
  void servingIsTheFallbackOnlyWhileItsCooldownLasts() {
    ProviderConnection backup = registry.createProvider(new ProviderConnection(null, "backup", ProviderDialect.OPENAI,
      "http://127.0.0.1:11435", "", "", 2));
    registry.updateSlot(Slot.SMALL, null, new ModelAssignment(Slot.SMALL, SlotRole.FALLBACK, backup.id(), "small-fb",
      "none", "", 0.0, 0.0, null), false, false);
    slots.callOnce(Slot.SMALL, "test", member -> {
      if (member.servedBy().role() == SlotRole.PRIMARY) {
        throw InternalServerException.builder().statusCode(503).headers(Headers.builder().build()).build();
      }
      return "ok";
    });

    clock.advance(Duration.ofMinutes(1));
    SlotOverview cooling = status.status().slots().getFirst();
    assertThat(cooling.serving()).isEqualTo(SlotRole.FALLBACK);
    assertThat(cooling.since()).isEqualTo(T0);
    assertThat(cooling.cooldownUntil()).isEqualTo(T0.plus(Duration.ofMinutes(5)));
    assertThat(cooling.lastSwitchReason()).isNotBlank();
    assertThat(cooling.fallback().providerName()).isEqualTo("backup");

    clock.advance(Duration.ofMinutes(5));
    SlotOverview expired = status.status().slots().getFirst();
    assertThat(expired.serving()).isEqualTo(SlotRole.PRIMARY);
    assertThat(expired.since()).isEqualTo(T0.plus(Duration.ofMinutes(5)));
    assertThat(expired.cooldownUntil()).isNull();
    assertThat(expired.lastSwitchReason()).isEqualTo(cooling.lastSwitchReason());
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
