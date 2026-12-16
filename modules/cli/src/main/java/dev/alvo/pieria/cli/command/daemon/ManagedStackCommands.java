package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ComposeProject;
import dev.alvo.pieria.cli.modules.stack.DockerCli;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import dev.alvo.pieria.cli.modules.stack.Preflight;

import java.util.Optional;

/** What the lifecycle commands share: they act only on a stack {@code pieria setup} created. */
final class ManagedStackCommands {

  private ManagedStackCommands() {
  }

  /** True when the CLI manages the stack; otherwise says how to get there and returns false. */
  static boolean requireSetUp(ManagedStack stack, Optional<DockerCli> docker, Logger log) {
    if (stack.isSetUp()) {
      return true;
    }
    log.error("Pieria's containers are not managed by this CLI yet. Run `pieria setup`.");
    docker.flatMap(ComposeProject::find)
      .filter(existing -> existing.directory() != null)
      .ifPresent(existing -> log.error("A pieria Compose project runs from {}; `pieria setup` can take it over.",
        existing.directory()));
    return false;
  }

  /** Runs every preflight check against the console's port; false after printing the first failure. */
  static boolean preflight(ManagedStack stack, Logger log) {
    return report(Preflight.forThisMachine(consolePort(stack)).run(), log);
  }

  /** Runs the Docker checks only, for commands that bind no port; false after printing the first failure. */
  static boolean engineChecks(Logger log) {
    return report(Preflight.forThisMachine(Preflight.CONSOLE_PORT).runEngineChecks(), log);
  }

  /**
   * The port the console publishes: from the managed configuration, including the user's override,
   * when there is one, else the default.
   */
  static int consolePort(ManagedStack stack) {
    if (!stack.isSetUp()) {
      return Preflight.CONSOLE_PORT;
    }
    return DockerCli.locate()
      .map(docker -> new ComposeProject(docker, stack.directory()).configuredConsolePort())
      .flatMap(port -> port.isPresent() ? Optional.of(port.getAsInt()) : Optional.empty())
      .orElse(Preflight.CONSOLE_PORT);
  }

  private static boolean report(Preflight.Report report, Logger log) {
    Optional<Preflight.Check> failure = report.failure();
    failure.ifPresent(check -> log.error("{}", check.detail()));
    return failure.isEmpty();
  }

  static void printRunning(Logger log, String consoleUrl) {
    log.info("Pieria is running: {}/console/", consoleUrl);
  }
}
