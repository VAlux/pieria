package dev.alvo.pieria.cli.command.context;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.mapping.ProfileResolver;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

@Command(name = "context", mixinStandardHelpOptions = true,
  description = "Get ranked evidence within a token budget or expand a context handle.")
public final class ContextCommand implements Callable<Integer> {
  @Spec CommandLine.Model.CommandSpec spec;

  @Parameters(index = "0", arity = "0..1", paramLabel = "<query>", description = "Evidence to retrieve.")
  String query;

  @Option(names = "--expand", paramLabel = "<handle>", description = "Open one piece of an earlier result.")
  String handle;

  @Option(names = {"--token-budget", "--budget"}, description = "o200k_base tokens, 1 to 16384 (default 1500).")
  Integer budget;

  @Option(names = "--profile", description = "Profile name (default from project).")
  String profile;

  @Option(names = "--project-dir", description = "Resolve the profile from this directory.")
  Path projectDir = Path.of("");

  @Option(names = "--daemon-url", description = "Daemon base URL.")
  String daemonUrl;

  @Option(names = "--as-of", description = "World time, ISO timestamp with offset.")
  String asOf;

  @Option(names = "--known-as-of", description = "Knowledge cutoff, ISO timestamp with offset.")
  String knownAsOf;

  @Option(names = "--source", description = "Include a source ID. Repeatable.")
  List<String> sources;

  @Option(names = "--exclude-source", description = "Exclude a source ID. Repeatable.")
  List<String> excluded;

  @Option(names = "--json", description = "Print metadata, token counts and omitted handles as JSON.")
  boolean json;

  @Override
  public Integer call() {
    var cli = spec.commandLine();
    if ((query == null) == (handle == null)) {
      throw new CommandLine.ParameterException(cli, "Provide either a query or --expand <handle>.");
    }
    if (handle != null && (asOf != null || knownAsOf != null || sources != null || excluded != null)) {
      throw new CommandLine.ParameterException(cli, "Expansion inherits the original times and source filters.");
    }
    String name = profile == null ? ProfileResolver.create(projectDir.toAbsolutePath().normalize()).resolve()
      : ProfileResolver.normalize(profile);
    ProfileClient client = new ProfileClient(DaemonUrls.resolve(daemonUrl), BuildInfo.clientIdentity());
    try {
      ContextResponse result = handle == null
        ? client.context(name, new ContextRequest(query, budget, asOf, knownAsOf, sources, excluded))
        : client.expandContext(name, new ContextRequest.Expand(handle, budget));
      if (json) cli.getOut().println(client.toJson(result));
      else cli.getOut().print(result.text());
      cli.getOut().flush();
      return 0;
    } catch (DaemonClientException e) {
      cli.getErr().println(e.getMessage());
      return 1;
    }
  }
}
