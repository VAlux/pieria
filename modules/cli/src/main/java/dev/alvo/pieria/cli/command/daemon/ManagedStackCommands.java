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

  /** Runs the preflight checks; false after printing the first failure. */
  static boolean preflight(Logger log) {
    Optional<Preflight.Check> failure = Preflight.forThisMachine().run().failure();
    failure.ifPresent(check -> log.error("{}", check.detail()));
    return failure.isEmpty();
  }

  static void printRunning(Logger log, String consoleUrl) {
    log.info("Pieria is running: {}/console/", consoleUrl);
  }
}
