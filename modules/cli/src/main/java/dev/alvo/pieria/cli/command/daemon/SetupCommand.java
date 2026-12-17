package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ComposeProject;
import dev.alvo.pieria.cli.modules.stack.ComposeTemplate;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ExistingProject;
import dev.alvo.pieria.cli.modules.stack.ManagedSettings;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import dev.alvo.pieria.cli.modules.stack.Preflight;
import dev.alvo.pieria.cli.modules.stack.StackLauncher;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.Console;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Callable;

/**
 * {@code pieria setup} — takes a machine with Docker to a running, healthy Pieria. It checks Docker,
 * writes the Compose file built into this CLI into the directory the CLI manages, starts the
 * containers, and waits for the daemon. Re-running it is safe. Model providers are configured
 * afterwards, by the user.
 *
 * <p>Exit codes: {@code 0} running and healthy (or every check passed with {@code --check}),
 * {@code 1} anything else.
 */
@Command(
  name = "setup",
  description = "Check Docker, then start Pieria's containers and keep them managed by this CLI.",
  mixinStandardHelpOptions = true
)
public final class SetupCommand implements Callable<Integer> {

  @Option(names = "--check", description = "Only check that Docker can run Pieria, and report every check.")
  boolean check;

  @Option(names = "--yes", description = "Take over a pieria Compose project running from another directory without asking.")
  boolean yes;

  @Option(names = "--force", description = "Start even when the running containers are a newer release than this CLI.")
  boolean force;

  @Option(names = "--registry", defaultValue = "${env:PIERIA_REGISTRY}", paramLabel = "<prefix>",
    description = "Pull images from this registry prefix instead of ghcr.io/valux (default: $PIERIA_REGISTRY).")
  String registry;

  @Option(names = "--image-tag", hidden = true, description = "Run these images instead of this CLI's release; '' clears it.")
  String imageTag;

  @Option(names = "--timeout", defaultValue = "120", paramLabel = "<seconds>",
    description = "How long to wait for Pieria to become healthy (default: ${DEFAULT-VALUE}).")
  int timeoutSeconds;

  private final Logger log = new Logger();

  @Override
  public Integer call() {
    ManagedStack stack = ManagedStack.locate();
    Preflight.Report report = Preflight.forThisMachine(ManagedStackCommands.consolePort(stack)).run();
    if (check) {
      report.checks().forEach(result -> log.info(result.ok() ? "✓ {}" : "✗ {}: {}", result.name(), result.detail()));
      return report.ok() ? 0 : 1;
    }
    Optional<Preflight.Check> failure = report.failure();
    if (failure.isPresent()) {
      log.error("{}", failure.get().detail());
      return 1;
    }

    DockerCli docker = DockerCli.locate().orElseThrow();
    Optional<ExistingProject> existing = ComposeProject.find(docker);
    if (existing.isPresent() && existing.get().directory() != null && !existing.get().managedBy(stack.directory())) {
      if (!adopt(stack, existing.get().directory())) {
        return 1;
      }
    }

    ManagedSettings settings = stack.settings();
    if (registry != null) {
      settings = settings.withRegistry(registry);
    }
    if (imageTag != null) {
      settings = settings.withImageTag(imageTag);
    }
    Optional<String> url = new StackLauncher(docker, stack, ComposeTemplate.embedded(), log)
      .launch(settings, Duration.ofSeconds(timeoutSeconds), force);
    if (url.isEmpty()) {
      return 1;
    }
    log.info("Pieria is running: {}/console/", url.get());
    log.info("Next:");
    log.info("  Configure a model provider in the console's Models page, or with `pieria models`.");
    log.info("  Connect a coding tool: pieria harness install claude-code   (or codex, opencode)");
    return 0;
  }

  /** Takes over a project started by hand from {@code old}; false when the user did not agree. */
  private boolean adopt(ManagedStack stack, Path old) {
    if (!yes) {
      Console console = System.console();
      if (console == null || !console.isTerminal()) {
        log.error("A pieria Compose project already runs from {}. Run `pieria setup --yes` to let this CLI manage it.", old);
        return false;
      }
      log.info("A pieria Compose project already runs from {}.", old);
      log.info("This CLI will manage it from {} instead: it copies compose.override.yaml and .env from there when "
        + "they are not here yet, then recreates the containers. The data volume is kept.", stack.directory());
      String answer = console.readLine("Continue? [y/N] ");
      if (answer == null || !answer.strip().toLowerCase(Locale.ROOT).startsWith("y")) {
        log.info("Nothing changed.");
        return false;
      }
    }
    for (String name : stack.adoptFrom(old)) {
      log.info("Copied {} from {}.", name, old);
    }
    if (stack.overrideHasRelativePaths()) {
      log.error("compose.override.yaml uses relative paths, which now resolve against {}. "
        + "Change them to absolute paths.", stack.directory());
    }
    log.info("{} is no longer used; Pieria now runs from {}.", old, stack.directory());
    return true;
  }
}
