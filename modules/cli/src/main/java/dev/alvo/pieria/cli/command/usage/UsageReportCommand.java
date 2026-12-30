package dev.alvo.pieria.cli.command.usage;

import dev.alvo.pieria.api.request.UsageReportRequest;
import dev.alvo.pieria.api.request.UsageReportRequest.Event;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.mapping.ProfileResolver;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

/** {@code pieria usage report}: an agent says which pieces of a context it cited or acted on. */
@Command(name = "report", mixinStandardHelpOptions = true,
  description = "Report which pieces of a context you cited or acted on. Ask with 'pieria context --usage' first.")
public final class UsageReportCommand implements Callable<Integer> {
  @Spec CommandSpec spec;

  @Option(names = "--receipt", required = true, description = "The receipt 'pieria context --usage' printed.")
  String receipt;

  @Option(names = "--applied", paramLabel = "<handle>", description = "A piece that informed what you did. Repeatable.")
  List<String> applied = List.of();

  @Option(names = "--mentioned", paramLabel = "<handle>", description = "A piece you cited. Repeatable.")
  List<String> mentioned = List.of();

  @Option(names = "--profile", description = "Profile name (default from project).")
  String profile;

  @Option(names = "--project-dir", description = "Resolve the profile from this directory.")
  Path projectDir = Path.of("");

  @Option(names = "--daemon-url", description = "Daemon base URL.")
  String daemonUrl;

  @Override
  public Integer call() {
    List<Event> events = Stream.concat(applied.stream().map(handle -> new Event(handle, "applied")),
      mentioned.stream().map(handle -> new Event(handle, "mentioned"))).toList();
    if (events.isEmpty() || events.size() > UsageReportRequest.MAX_EVENTS) {
      throw new CommandLine.ParameterException(spec.commandLine(), "Name 1 to " + UsageReportRequest.MAX_EVENTS + " pieces with --applied or --mentioned.");
    }
    String name = profile == null ? ProfileResolver.create(projectDir.toAbsolutePath().normalize()).resolve() : ProfileResolver.normalize(profile);
    try {
      new ProfileClient(DaemonUrls.resolve(daemonUrl), BuildInfo.clientIdentity()).reportUsage(name, new UsageReportRequest(receipt, events));
      return 0;
    } catch (DaemonClientException e) {
      spec.commandLine().getErr().println(e.getMessage());
      return 1;
    }
  }
}
