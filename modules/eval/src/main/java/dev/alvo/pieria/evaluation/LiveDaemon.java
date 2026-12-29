package dev.alvo.pieria.evaluation;

import dev.alvo.pieria.PieriaApplication;
import dev.alvo.pieria.model.slots.ModelSlotRegistry;
import dev.alvo.pieria.model.slots.ModelSlotsService;
import dev.alvo.pieria.model.slots.ModelSlots;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.SlotState;
import dev.alvo.pieria.model.slots.StoredAssignment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Boots the <em>real</em> Pieria daemon in-process — the full {@link PieriaApplication} web stack
 * (REST controllers, the embedded {@code SqliteMemoryStore} with sqlite-vec + FTS5, the async
 * vectorization outbox worker, RRF fusion, the live model gateway) — on a random loopback port,
 * pointed at a throwaway {@link EvalHome}.
 *
 * <p>This is what makes the benchmark "real": the harness does not instantiate the ingestion and
 * retrieval services against a stub store. It drives this daemon over HTTP exactly as a harness or
 * the console would, so LoCoMo numbers reflect the deployed pipeline and config rather than a
 * lexical-only approximation.
 *
 * <p>LoCoMo needs a reachable model provider (Ollama by default) for extraction/synthesis/embeddings,
 * so it is never run in CI. The context suite points the same daemon at a deterministic stub and is. The vectorization scheduler is intentionally left at its production
 * default (enabled) so vectors are actually written and the vector channels are warm by the time the
 * harness recalls.
 */
public final class LiveDaemon implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(LiveDaemon.class);

  private final ConfigurableApplicationContext context;
  private final EvalHome home;
  private final String baseUrl;

  private LiveDaemon(ConfigurableApplicationContext context, EvalHome home, String baseUrl) {
    this.context = Objects.requireNonNull(context, "context");
    this.home = Objects.requireNonNull(home, "home");
    this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
  }

  /**
   * Boots the daemon with {@code configFile} (nullable) layered over the bundled defaults, so the
   * benchmark measures the pipeline the operator actually deploys rather than the shipped defaults,
   * then saves the providers and slots of {@code modelsFile} (nullable; without it the seeded local
   * provider runs). A models file that changes the embedding model needs one restart to promote it,
   * so the daemon is started again over the same home when anything is left pending.
   */
  public static LiveDaemon start(Path configFile, Path modelsFile) {
    return start(configFile, modelsFile, List.of());
  }

  /** As {@link #start(Path, Path)}, with {@code extraArgs} ({@code --property=value}) that outrank the config file. */
  public static LiveDaemon start(Path configFile, Path modelsFile, List<String> extraArgs) {
    EvalHome home = EvalHome.create();

    SpringApplication application = new SpringApplication(PieriaApplication.class);
    application.setWebApplicationType(WebApplicationType.SERVLET);

    List<String> args = new ArrayList<>(List.of(
      // server.port=8077 is pinned in application.properties; 0 gets us a free random port.
      "--server.port=0",
      "--server.address=127.0.0.1",
      "--pieria.daemon.host=127.0.0.1",
      // Tear the server down immediately on close instead of a 30s graceful drain — the harness
      // owns the daemon's whole lifecycle, so there is no external client to wait for.
      "--server.shutdown=immediate"));
    args.addAll(extraArgs);
    args.addAll(home.springArgs(configFile));
    String[] argv = args.toArray(String[]::new);

    ConfigurableApplicationContext context = null;
    try {
      context = application.run(argv);
      if (modelsFile != null) {
        ModelSlotRegistry registry = context.getBean(ModelSlotRegistry.class);
        EvalModels.read(modelsFile).apply(context.getBean(ModelSlotsService.class));
        if (registry.assignments().stream().anyMatch(StoredAssignment::pending)) {
          log.info("restarting the eval daemon to apply the embedding model from {}", modelsFile);
          context.close();
          context = application.run(argv);
        }
      }
      int port = ((WebServerApplicationContext) context).getWebServer().getPort();
      String baseUrl = "http://127.0.0.1:" + port;
      log.info("live eval daemon up at {} (home {})", baseUrl, home.root());
      return new LiveDaemon(context, home, baseUrl);
    } catch (RuntimeException e) {
      if (context != null) {
        context.close();
      }
      home.close();
      throw e;
    }
  }

  /** Base URL of the running daemon, e.g. {@code http://127.0.0.1:54321}. */
  public String baseUrl() {
    return baseUrl;
  }

  /**
   * Non-secret model identity persisted with the benchmark report: each slot's primary and fallback
   * as {@code provider · model}, by provider name and never by URL.
   */
  public Map<String, String> modelMetadata() {
    Map<String, String> metadata = new LinkedHashMap<>();
    for (SlotState state : context.getBean(ModelSlots.class).states()) {
      metadata.put(state.slot().wire() + " primary", describe(state.primary()));
      if (state.fallback() != null) {
        metadata.put(state.slot().wire() + " fallback", describe(state.fallback()));
      }
    }
    return Collections.unmodifiableMap(metadata);
  }

  /** The effective values of every property under {@code prefix}, sorted, so a report can say what it measured. */
  public Map<String, String> settings(String prefix) {
    Map<String, String> settings = new TreeMap<>();
    for (PropertySource<?> source : context.getEnvironment().getPropertySources()) {
      if (source instanceof EnumerablePropertySource<?> listed) {
        for (String name : listed.getPropertyNames()) {
          if (name.startsWith(prefix)) settings.computeIfAbsent(name, context.getEnvironment()::getProperty);
        }
      }
    }
    return settings;
  }

  private static String describe(ServedBy member) {
    return member.providerName() + " \u00b7 " + member.model();
  }

  @Override
  public void close() {
    try {
      context.close();
    } finally {
      home.close();
    }
  }
}
