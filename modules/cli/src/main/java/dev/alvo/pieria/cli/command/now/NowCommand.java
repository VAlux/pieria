package dev.alvo.pieria.cli.command.now;

import dev.alvo.pieria.api.response.NowResponse;
import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.HealthClient;
import dev.alvo.pieria.client.ImportanceClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;
import dev.alvo.pieria.mapping.ProfileResolver;
import dev.alvo.pieria.tools.StringKit;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * {@code pieria now} — what matters now, in four Eisenhower groups: important and urgent, important
 * and not urgent, urgent and not important, neither. Prints the first page of each group.
 */
@Command(
  name = "now",
  description = "Show what matters now, grouped by importance and urgency",
  mixinStandardHelpOptions = true
)
public final class NowCommand implements Callable<Integer> {

  private static final int URGENCY_WIDTH = 18;
  private static final int CONTENT_WIDTH = 80;
  private static final DateTimeFormatter END_OF_DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

  private final Logger log = new Logger();

  @Spec
  CommandSpec spec;

  @Option(names = "--project-dir", description = "Project directory used to auto-derive the profile (default: current directory).")
  Path projectDir = Path.of("");

  @Option(names = "--profile", description = "Explicit profile slug; omit to auto-derive per directory.")
  String profile;

  @Option(names = "--daemon-url", description = "Daemon base URL (default: $PIERIA_DAEMON_URL or http://127.0.0.1:8077).")
  String daemonUrl;

  @Option(names = "--as-of", paramLabel = "<DATE|ISO>",
    description = "Read the view as of a date (end of that day) or a full ISO timestamp with an offset.")
  String asOf;

  @Option(names = "--limit", paramLabel = "<n>", description = "Items shown per group (default: ${DEFAULT-VALUE}).")
  int limit = 10;

  @Override
  public Integer call() {
    String sentAsOf = asOf == null ? null : toTimestamp(asOf);
    String resolvedProfile = profile != null && !profile.isBlank()
      ? ProfileResolver.normalize(profile)
      : ProfileResolver.create(projectDir.toAbsolutePath().normalize()).resolve();
    String url = DaemonUrls.resolve(daemonUrl);

    if (!new HealthClient(url, BuildInfo.clientIdentity()).reachable()) {
      return daemonDown(url);
    }
    try {
      NowResponse now = new ImportanceClient(url, BuildInfo.clientIdentity())
        .now(resolvedProfile, sentAsOf, null, limit, null);
      print(resolvedProfile, now);
      return 0;
    } catch (DaemonUnavailableException e) {
      return daemonDown(url);
    } catch (DaemonClientException e) {
      log.error("Could not read the Now view for '{}': {}", resolvedProfile, e.getMessage());
      return 1;
    }
  }

  private void print(String profileName, NowResponse now) {
    log.info("Now · {} · as of {}", profileName, day(now.asOf()));
    if (now.waiting() > 0) {
      log.info("{} waiting for assessment", count(now.waiting()));
    }
    if (now.failed() > 0) {
      log.info("{} could not be assessed", count(now.failed()));
    }
    log.info("");
    for (NowResponse.Group group : now.groups()) {
      log.info("{} {} ({})", group.group() <= 2 ? "●" : "○", group.title(), count(group.count()));
      for (NowResponse.Item item : group.items()) {
        String owner = now.multiSpace() && item.profile() != null ? "  [" + item.profile() + "]" : "";
        log.info("  {} {}{}", pad(StringKit.nullToEmpty(item.urgency())),
          StringKit.truncate(item.content(), CONTENT_WIDTH), owner);
      }
    }
  }

  private static String pad(String label) {
    return label.length() >= URGENCY_WIDTH ? label : label + " ".repeat(URGENCY_WIDTH - label.length());
  }

  private static String count(long value) {
    return String.format(Locale.ROOT, "%,d", value);
  }

  /** The date part of the response's instant, in the system zone; the raw text when it does not parse. */
  private static String day(String instant) {
    try {
      return OffsetDateTime.parse(instant).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate().toString();
    } catch (DateTimeParseException | NullPointerException e) {
      return String.valueOf(instant);
    }
  }

  /** A date becomes the end of that day at the system zone's offset; a full offset timestamp stays as given. */
  private String toTimestamp(String value) {
    try {
      OffsetDateTime.parse(value);
      return value;
    } catch (DateTimeParseException ignored) {
      // not a full timestamp; try a plain date
    }
    try {
      return LocalDate.parse(value).atTime(23, 59, 59).atZone(ZoneId.systemDefault()).format(END_OF_DAY);
    } catch (DateTimeParseException e) {
      throw new CommandLine.ParameterException(spec.commandLine(),
        "Invalid value for --as-of: '" + value + "' (use yyyy-MM-dd or an ISO timestamp with an offset).");
    }
  }

  private int daemonDown(String url) {
    log.error("Pieria daemon is not reachable at {}.", url);
    log.error("Start it with 'docker compose up -d' and re-run 'pieria now'.");
    return 3;
  }
}
