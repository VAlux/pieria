package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.client.HealthClient;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Brings the managed stack to the release this CLI carries: refuse to start older images over data a
 * newer daemon has migrated, write the Compose file, start the containers, and wait until the daemon
 * answers its health check. A failure prints the evidence (container states and the daemon's last log
 * lines) instead of leaving the user to guess.
 */
public final class StackLauncher {

  private static final int EVIDENCE_LOG_LINES = 40;

  private final DockerCli docker;
  private final ManagedStack stack;
  private final ComposeTemplate template;
  private final Logger log;
  private final ComposeProject project;

  public StackLauncher(DockerCli docker, ManagedStack stack, ComposeTemplate template, Logger log) {
    this.docker = docker;
    this.stack = stack;
    this.template = template;
    this.log = log;
    this.project = new ComposeProject(docker, stack.directory());
  }

  /** Starts the stack with {@code settings}; the console URL once healthy, or empty after reporting a failure. */
  public Optional<String> launch(ManagedSettings settings, Duration timeout, boolean force) {
    String tag = template.renderedTag(settings);
    List<String> running = ComposeProject.projectImages(docker).stream()
      .map(image -> new ContainerState("", "", "", image).tag()).toList();
    Optional<String> newer = StackVersions.newerThan(tag, running);
    if (newer.isPresent()) {
      if (!force) {
        log.error("The containers run {}, newer than this CLI ({}). Update the CLI with `pieria update --version {}`, "
          + "or pass --force.", newer.get(), tag, newer.get());
        return Optional.empty();
      }
      log.error("Starting {} over containers that ran {}, because --force was given.", tag, newer.get());
    }

    stack.write(template, settings);
    int code = project.up();
    if (code != 0) {
      log.error("Docker Compose could not pull or start Pieria's images (exit {}). Check the output above, "
        + "your network, and access to {}.", code, settings.effectiveRegistry());
      return Optional.empty();
    }
    return awaitHealthy(timeout);
  }

  /** Waits for the daemon's health check through the console's published port. */
  public Optional<String> awaitHealthy(Duration timeout) {
    Optional<String> url = project.consoleUrl();
    if (url.isEmpty()) {
      log.error("Docker reports no published port for Pieria's console.");
      printEvidence();
      return Optional.empty();
    }
    log.info("Waiting for Pieria to become healthy (up to {} seconds)…", timeout.toSeconds());
    if (new HealthClient(url.get()).awaitHealthy(timeout)) {
      return url;
    }
    log.error("Pieria did not become healthy within {} seconds.", timeout.toSeconds());
    printEvidence();
    return Optional.empty();
  }

  private void printEvidence() {
    print(project.psTable());
    log.error("Last {} lines of the daemon's log:", EVIDENCE_LOG_LINES);
    print(project.recentLogs(EVIDENCE_LOG_LINES));
  }

  private void print(CommandRunner.Result result) {
    String output = result.output().stripTrailing();
    if (!output.isEmpty()) {
      log.error("{}", output);
    }
  }
}
