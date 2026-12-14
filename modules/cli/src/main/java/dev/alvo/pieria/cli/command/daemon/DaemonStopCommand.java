package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.log.Logger;
import picocli.CommandLine.Command;

@Command(name = "stop", description = "Show the Docker Compose command to stop the daemon.",
  mixinStandardHelpOptions = true)
public final class DaemonStopCommand implements Runnable {

  @Override
  public void run() {
    new Logger().info("From the directory containing compose.yaml, run `docker compose stop`.");
  }
}
