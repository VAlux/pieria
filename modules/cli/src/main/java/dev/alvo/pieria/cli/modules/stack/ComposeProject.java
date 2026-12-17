package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.modules.update.CommandRunner;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The {@code pieria} Compose project in the directory this CLI manages. Every call names that
 * directory and the project explicitly, so Compose reads {@code compose.yaml},
 * {@code compose.override.yaml} and {@code .env} from there by its own rules, and the project (and
 * its {@code pieria_data} volume) is the same one the release's Compose file has always created.
 *
 * <p>Docker's JSON output is read as a tree, never bound to types, so the native image needs no
 * reflection configuration for it.
 */
public final class ComposeProject {

  public static final String NAME = "pieria";

  private static final ObjectMapper JSON = JsonMapper.builder().build();

  private final DockerCli docker;
  private final Path directory;

  public ComposeProject(DockerCli docker, Path directory) {
    this.docker = docker;
    this.directory = directory;
  }

  /** Creates or updates the containers, pulling only images that are not present yet. */
  public int up() {
    return docker.stream(args("up", "-d", "--pull", "missing"));
  }

  public int stop() {
    return docker.stream(args("stop"));
  }

  public int restart(String service) {
    return docker.stream(args("restart", service));
  }

  public int logs(boolean follow, int tail, String service) {
    List<String> rest = new ArrayList<>(List.of("logs"));
    if (follow) {
      rest.add("--follow");
    }
    rest.addAll(List.of("--tail", Integer.toString(tail), service));
    return docker.stream(args(rest.toArray(String[]::new)));
  }

  /** The daemon's last {@code tail} log lines, captured for an error report. */
  public CommandRunner.Result recentLogs(int tail) {
    return docker.capture(args("logs", "--no-color", "--tail", Integer.toString(tail), "daemon"));
  }

  /** {@code ps --all} as a table, captured for an error report. */
  public CommandRunner.Result psTable() {
    return docker.capture(args("ps", "--all"));
  }

  /** Every container of the project, running or not. Empty when Docker cannot say. */
  public List<ContainerState> containers() {
    CommandRunner.Result result = docker.capture(args("ps", "--all", "--format", "json"));
    if (!result.ok()) {
      return List.of();
    }
    List<ContainerState> states = new ArrayList<>();
    String output = result.output().strip();
    // Compose 2.21+ prints one object per line; older versions print one array.
    List<String> documents = output.startsWith("[") ? List.of(output) : output.lines().toList();
    for (String document : documents) {
      if (document.isBlank()) {
        continue;
      }
      JsonNode node = readTree(document);
      if (node == null) {
        continue;
      }
      if (node.isArray()) {
        node.forEach(element -> states.add(state(element)));
      } else {
        states.add(state(node));
      }
    }
    return states;
  }

  /** The console's address on this machine, from the port Compose actually published. */
  public Optional<String> consoleUrl() {
    CommandRunner.Result result = docker.capture(args("port", "console", "8080"));
    if (!result.ok()) {
      return Optional.empty();
    }
    String line = result.output().lines().map(String::strip).filter(s -> !s.isEmpty())
      .reduce((first, second) -> second).orElse("");
    int colon = line.lastIndexOf(':');
    if (colon <= 0 || colon == line.length() - 1) {
      return Optional.empty();
    }
    String host = line.substring(0, colon);
    String port = line.substring(colon + 1);
    if (host.equals("0.0.0.0") || host.equals("[::]")) {
      host = "127.0.0.1";
    }
    return Optional.of("http://" + host + ":" + port);
  }

  /**
   * The host port the console publishes in the merged configuration ({@code compose.yaml} plus the
   * user's override), so checks follow a port the user moved. Empty when Compose cannot say.
   */
  public OptionalInt configuredConsolePort() {
    CommandRunner.Result result = docker.capture(args("config", "--format", "json"));
    if (!result.ok()) {
      return OptionalInt.empty();
    }
    JsonNode config = readTree(result.output().strip());
    if (config == null) {
      return OptionalInt.empty();
    }
    for (JsonNode port : config.path("services").path("console").path("ports")) {
      if (port.path("target").asInt(-1) == 8080) {
        try {
          return OptionalInt.of(Integer.parseInt(port.path("published").asString("").strip()));
        } catch (NumberFormatException e) {
          return OptionalInt.empty();
        }
      }
    }
    return OptionalInt.empty();
  }

  /** Whether a container of the {@code pieria} project publishes {@code port}, running or restarting. */
  public static boolean publishesPort(DockerCli docker, int port) {
    CommandRunner.Result result = docker.capture(List.of("ps", "--filter", "label=com.docker.compose.project=" + NAME,
      "--filter", "publish=" + port, "--quiet"));
    return result.ok() && !result.output().isBlank();
  }

  /** The {@code pieria} project Docker knows about, wherever it runs from, if there is one. */
  public static Optional<ExistingProject> find(DockerCli docker) {
    CommandRunner.Result result = docker.capture(List.of("compose", "ls", "--all", "--format", "json"));
    if (!result.ok()) {
      return Optional.empty();
    }
    JsonNode projects = readTree(result.output().strip());
    if (projects == null || !projects.isArray()) {
      return Optional.empty();
    }
    for (JsonNode project : projects) {
      if (NAME.equals(project.path("Name").asString(""))) {
        List<Path> files = Arrays.stream(project.path("ConfigFiles").asString("").split(","))
          .map(String::strip).filter(s -> !s.isEmpty()).map(Path::of).toList();
        return Optional.of(new ExistingProject(project.path("Status").asString(""), files));
      }
    }
    return Optional.empty();
  }

  /**
   * The images of every container labelled as part of the {@code pieria} project, wherever it was
   * started from. Read through plain {@code docker ps}, so it works before this CLI has written a
   * Compose file, which is when the downgrade check needs it.
   */
  public static List<String> projectImages(DockerCli docker) {
    CommandRunner.Result result = docker.capture(List.of("ps", "--all", "--filter",
      "label=com.docker.compose.project=" + NAME, "--format", "{{.Image}}"));
    if (!result.ok()) {
      return List.of();
    }
    return result.output().lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
  }

  private List<String> args(String... rest) {
    List<String> args = new ArrayList<>(List.of(
      "compose", "--project-directory", directory.toString(), "--project-name", NAME));
    args.addAll(List.of(rest));
    return args;
  }

  private static ContainerState state(JsonNode node) {
    return new ContainerState(node.path("Service").asString(""), node.path("State").asString(""),
      node.path("Health").asString(""), node.path("Image").asString(""));
  }

  private static JsonNode readTree(String text) {
    try {
      return JSON.readTree(text);
    } catch (JacksonException e) {
      return null;
    }
  }
}
