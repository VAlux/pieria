package dev.alvo.pieria.cli.command.usage;

import dev.alvo.pieria.api.response.UsageResponse;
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
import java.util.concurrent.Callable;

/** {@code pieria usage}: what clients did with a space's memories, if the space counts it. */
@Command(name = "usage", mixinStandardHelpOptions = true, subcommands = UsageReportCommand.class,
  description = "Show how a profile's memories were used. Off until you switch it on in the console's profile config.")
public final class UsageCommand implements Callable<Integer> {
  @Spec CommandSpec spec;

  @Option(names = "--days", description = "How many days to show, 1 to 30 (default: ${DEFAULT-VALUE}).")
  int days = 7;

  @Option(names = "--profile", description = "Profile name (default from project).")
  String profile;

  @Option(names = "--project-dir", description = "Resolve the profile from this directory.")
  Path projectDir = Path.of("");

  @Option(names = "--daemon-url", description = "Daemon base URL.")
  String daemonUrl;

  @Option(names = "--json", description = "Print the whole report as JSON.")
  boolean json;

  @Override
  public Integer call() {
    var out = spec.commandLine().getOut();
    String name = profile == null ? ProfileResolver.create(projectDir.toAbsolutePath().normalize()).resolve() : ProfileResolver.normalize(profile);
    ProfileClient client = new ProfileClient(DaemonUrls.resolve(daemonUrl), BuildInfo.clientIdentity());
    try {
      UsageResponse usage = client.usage(name, days);
      if (json) {
        out.println(client.toJson(usage));
        return 0;
      }
      if (!usage.enabled()) {
        out.println("Usage is not counted for '" + name + "'. Switch it on in the console, under Profile config.");
        return 0;
      }
      out.println("Usage of '" + name + "' over " + days + " days, collecting since " + usage.since());
      if (usage.totals().isEmpty()) out.println("  insufficient data");
      for (UsageResponse.Total total : usage.totals()) {
        var counts = total.counts();
        out.println(total.actor().equals("person") ? "People" : "Agents");
        out.println("  delivered  " + counts.delivered() + (counts.partial() > 0 ? " (" + counts.partial() + " in part)" : ""));
        out.println("  opened     " + rate(counts.opened(), counts.delivered(), "deliveries")
          + (counts.inspected() > 0 ? ", and " + counts.inspected() + " without a delivery" : ""));
        out.println("  mentioned  " + rate(counts.mentioned(), counts.mentionReporting(), "that would report it"));
        out.println("  used       " + rate(counts.applied(), counts.applyReporting(), "that would report it"));
      }
      if (usage.dropped() > 0) out.println("  " + usage.dropped() + " events were lost");
      out.println("Reports are voluntary, and none of this shows that a memory was right.");
      return 0;
    } catch (DaemonClientException e) {
      spec.commandLine().getErr().println(e.getMessage());
      return 1;
    } catch (IllegalArgumentException e) {
      throw new CommandLine.ParameterException(spec.commandLine(), e.getMessage());
    }
  }

  private static String rate(int part, int whole, String of) {
    return whole == 0 ? "insufficient data" : part + " of " + whole + " " + of;
  }
}
