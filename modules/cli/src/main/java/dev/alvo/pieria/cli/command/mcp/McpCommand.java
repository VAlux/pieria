package dev.alvo.pieria.cli.command.mcp;

import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.mcp.StdioGateway;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;

@Command(name = "mcp", description = "Serve Pieria's MCP tools over stdio.", mixinStandardHelpOptions = true)
public final class McpCommand implements Runnable {

  @Option(names = "--daemon-url", description = "Daemon base URL (default: $PIERIA_DAEMON_URL or http://127.0.0.1:8077).")
  String daemonUrl;

  @Override
  public void run() {
    String harness = System.getenv("PIERIA_HARNESS");
    StdioGateway.start(DaemonUrls.resolve(daemonUrl), harness == null || harness.isBlank() ? null : harness,
      BuildInfo.current(), Path.of("").toAbsolutePath(), System.in, System.out);
  }
}
