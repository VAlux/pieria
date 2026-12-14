package dev.alvo.pieria.status;

import dev.alvo.pieria.api.ApiVersion;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.DockerMode;
import dev.alvo.pieria.config.StorageProperties;
import dev.alvo.pieria.daemon.DaemonSupervisor;
import dev.alvo.pieria.model.slots.ModelSlotsService;
import dev.alvo.pieria.model.slots.ModelSlotsService.SlotOverview;
import dev.alvo.pieria.setup.BootstrapService;
import dev.alvo.pieria.setup.BootstrapService.SetupState;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.OptionalLong;

/**
 * Aggregates daemon readiness for {@code /pieria-status}: setup state (via {@link BootstrapService}),
 * the backend, each model slot and which of its members is serving, whether vector search actually
 * came up, and the vectorization outbox backlog. The outbox probe
 * is fail-open — a backend that does not support it (or a transient store error) yields no backlog
 * figure rather than a 500, so status stays informational.
 */
@Service
public class StatusService {

  private final BootstrapService setupService;
  private final StorageProperties storage;
  private final PieriaProperties pieria;
  private final MemoryStore store;
  private final Environment environment;
  private final DaemonSupervisor supervisor;
  private final ModelSlotsService models;
  private final String daemonVersion;
  private final DockerMode docker;

  public StatusService(BootstrapService setupService,
                       StorageProperties storage,
                       PieriaProperties pieria,
                       MemoryStore store,
                       Environment environment,
                       DaemonSupervisor supervisor,
                       ModelSlotsService models, DockerMode docker) {
    this.setupService = setupService;
    this.storage = storage;
    this.pieria = pieria;
    this.store = store;
    this.environment = environment;
    this.supervisor = supervisor;
    this.models = models;
    this.docker = docker;
    String version = StatusService.class.getPackage().getImplementationVersion();
    this.daemonVersion = version == null || version.isBlank() ? "dev" : version;
  }

  public StatusView status() {
    SetupState state = setupService.setupState();
    OptionalLong outboxDepth = outboxDepth();

    return new StatusView(
      state.directoriesReady() && state.databaseParentReady() ? "ready" : "initializing",
      state.paths().databaseFile().toString(),
      storage.backend(),
      store.isVectorSearchAvailable(),
      models.slots(),
      outboxDepth.isPresent() ? outboxDepth.getAsLong() : null,
      state,
      docker.enabled() ? DockerMode.BIND_ADDRESS : pieria.daemon().host(),
      boundPort(),
      ApiVersion.CURRENT,
      daemonVersion,
      docker.enabled() ? null : supervisor.mechanism(),
      docker.enabled());
  }

  /** The port actually listened on; differs from the configured one when it was set to 0. */
  private int boundPort() {
    Integer bound = environment.getProperty("local.server.port", Integer.class);
    return bound != null && bound > 0 ? bound : pieria.daemon().port();
  }

  private OptionalLong outboxDepth() {
    try {
      return store.vectorizationOutboxDepth();
    } catch (RuntimeException e) {
      return OptionalLong.empty();
    }
  }

  public record StatusView(
    String status,
    String databaseFile,
    String backend,
    boolean vectorSearch,
    List<SlotOverview> slots,
    Long outboxDepth,
    SetupState setup,
    String host,
    int port,
    int apiVersion,
    String daemonVersion,
    String restartMechanism,
    boolean dockerMode) {
  }
}
