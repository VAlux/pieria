package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import picocli.CommandLine.Command;

@Command(name = "restart", description = "Show the Docker Compose command to restart the daemon.",
  mixinStandardHelpOptions = true)
public final class DaemonRestartCommand implements Runnable {

  @Override
  public void run() {
    new Logger().info("From the directory containing compose.yaml, run `docker compose restart daemon`.");
  }
}
