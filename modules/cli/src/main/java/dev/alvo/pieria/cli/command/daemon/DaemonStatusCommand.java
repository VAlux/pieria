package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.api.response.HealthResponse;
import dev.alvo.pieria.api.response.SlotsResponse;
import dev.alvo.pieria.api.response.StatusResponse;
import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;
import dev.alvo.pieria.client.HealthClient;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.stack.ComposeProject;
import dev.alvo.pieria.cli.modules.stack.ComposeTemplate;
import dev.alvo.pieria.cli.modules.stack.ContainerState;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ManagedSettings;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import dev.alvo.pieria.cli.modules.stack.StackVersions;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * {@code pieria status} — report whether the daemon is running and, when it is, a rich
 * operational snapshot drawn from {@code /pieria-health} (overall health, db, model provider) and
 * {@code /pieria-status} (backend, model slots, paths, vectorization backlog).
 *
 * <p>Exit codes: {@code 0} up, {@code 5} reachable-but-degraded, {@code 3} unreachable — so scripts
 * can distinguish the three states.
 */
@Command(
  name = "status",
  description = "Report daemon health, configuration, and paths.",
  mixinStandardHelpOptions = true
)
public final class DaemonStatusCommand implements Callable<Integer> {

  @Option(names = "--daemon-url", description = "Daemon base URL (default: $PIERIA_DAEMON_URL or http://127.0.0.1:8077).")
  String daemonUrl;

  private final Logger log = new Logger();

  private void line(String label, String value) {
    log.info(String.format("  %-22s %s", label + ":", value == null ? "—" : value));
  }

  @Override
  public Integer call() {
    String url = DaemonUrls.resolve(daemonUrl);
    try {
      HealthClient.HealthStatusSnapshot snapshot = new HealthClient(url).snapshot();
      if (snapshot.healthy()) {
        log.info("Pieria daemon: UP ({})", url);
        printReport(snapshot.health(), snapshot.status());
        printContainers(ManagedStack.locate());
        return 0;
      }
      log.info("Pieria daemon: DEGRADED ({})", url);
      printReport(snapshot.health(), snapshot.status());
      printContainers(ManagedStack.locate());
      return 5;
    } catch (DaemonUnavailableException e) {
      log.error("Pieria daemon is not reachable at {}.", url);
      ManagedStack stack = ManagedStack.locate();
      printContainers(stack);
      log.error(stack.isSetUp() ? "Run `pieria start`." : "Run `pieria setup`.");
      return 3;
    }
  }

  /**
   * The containers of the stack this CLI manages. Printed whether or not the daemon answers, because
   * when it does not, the container state is what tells the user why.
   */
  private void printContainers(ManagedStack stack) {
    log.info("Containers:");
    Optional<DockerCli> docker = DockerCli.locate();
    if (docker.isEmpty()) {
      log.info("  Docker: not found");
      return;
    }
    if (!stack.isSetUp()) {
      log.info("  not managed by this CLI (run `pieria setup`)");
      return;
    }
    List<ContainerState> containers = new ComposeProject(docker.get(), stack.directory()).containers();
    if (containers.isEmpty()) {
      log.info("  none (run `pieria start`)");
    }
    for (ContainerState container : containers) {
      String health = container.health().isEmpty() ? "" : " (" + container.health() + ")";
      log.info(String.format("  %-8s %s%s  %s", container.service(), container.state(), health, container.tag()));
    }
    ManagedSettings settings = stack.settings();
    String pinned = ComposeTemplate.embedded().renderedTag(settings);
    containers.stream().filter(container -> container.service().equals("daemon")).findFirst()
      .map(ContainerState::tag)
      .filter(running -> StackVersions.isRelease(running) && StackVersions.isRelease(pinned) && !running.equals(pinned))
      .ifPresent(running -> log.info("  This CLI runs {}; the containers run {}. Run `pieria start` to match them.",
        pinned, running));
    if (settings.registry() != null) {
      log.info("  Registry override: {}", settings.registry());
    }
    if (settings.imageTag() != null) {
      log.info("  Image tag override: {}", settings.imageTag());
    }
  }

  private static String slotLabel(String slot) {
    return slot.isEmpty() ? "Model" : Character.toUpperCase(slot.charAt(0)) + slot.substring(1) + " model";
  }

  /**
   * {@code provider · model}, then the fallback, and a marker while the slot is serving its fallback.
   */
  private static String describe(SlotsResponse.SlotView slot) {
    StringBuilder text = new StringBuilder(member(slot.primary()));
    if (slot.fallback() != null) {
      text.append(", fallback ").append(member(slot.fallback()));
    }
    if ("fallback".equals(slot.serving())) {
      text.append(" [on fallback");
      if (slot.cooldownUntil() != null) {
        text.append(" until ").append(slot.cooldownUntil());
      }
      text.append(']');
    }
    if (slot.pendingPrimary() != null) {
      text.append(" (after restart: ").append(member(slot.pendingPrimary())).append(')');
    }
    return text.toString();
  }

  private static String member(SlotsResponse.AssignmentView member) {
    return member == null ? "—" : member.providerName() + " · " + member.model();
  }

  private void printReport(HealthResponse health, StatusResponse status) {
    if (health != null) {
      line("Health", health.status());
      line("Database", health.db());
      line("Model provider", health.modelProvider());
    }
    if (status == null) {
      log.info("  (status detail unavailable)");
      return;
    }
    line("Setup", status.status());
    line("Backend", status.backend());
    // Called out explicitly because the daemon falls back to FTS-only without failing when the
    // sqlite-vec extension does not load; "disabled" here is the visible symptom.
    line("Vector search", status.vectorSearch() ? "enabled" : "disabled");
    if (status.slots() != null) {
      status.slots().forEach(slot -> line(slotLabel(slot.slot()), describe(slot)));
    }
    line("Database path", status.databasePath());
    line("Vectorization backlog",
      status.vectorizationOutboxDepth() == null ? "unknown" : status.vectorizationOutboxDepth().toString());

    StatusResponse.Setup setup = status.setup();
    if (setup != null) {
      line("Directories ready", Boolean.toString(setup.directoriesReady()));
      line("Model status", setup.modelStatus());
      line("Config dir", setup.configDir());
      line("Logs dir", setup.logsDir());
      line("Runtime dir", setup.runtimeDir());
    }
  }
}
