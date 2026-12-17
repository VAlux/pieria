package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.tools.os.OsFamily;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that this machine can run Pieria's containers before anything is written or started. The
 * checks run in order and stop at the first failure, whose detail says what is wrong and what to do.
 * Model providers are deliberately not checked: the provider is the user's choice, made later.
 */
public final class Preflight {

  public static final int CONSOLE_PORT = 8077;

  private static final int MIN_ENGINE_MAJOR = 28;
  private static final int[] MIN_COMPOSE = {2, 21, 0};
  private static final String MIN_COMPOSE_TEXT = "2.21.0";
  private static final Pattern NUMBERS = Pattern.compile("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?");

  /** One check: its name, whether it passed, and for a failure what to do about it. */
  public record Check(String name, boolean ok, String detail) {
  }

  /** The checks that ran, in order. */
  public record Report(List<Check> checks) {

    public boolean ok() {
      return checks.stream().allMatch(Check::ok);
    }

    public Optional<Check> failure() {
      return checks.stream().filter(check -> !check.ok()).findFirst();
    }
  }

  private final Optional<DockerCli> docker;
  private final OsFamily os;
  private final int port;

  public Preflight(Optional<DockerCli> docker, OsFamily os, int port) {
    this.docker = docker;
    this.os = os;
    this.port = port;
  }

  /** The checks for this machine, against the loopback port the console publishes. */
  public static Preflight forThisMachine(int port) {
    return new Preflight(DockerCli.locate(), OsFamily.detect(), port);
  }

  /** Every check, including that the console's port is free or already Pieria's. */
  public Report run() {
    Report engine = runEngineChecks();
    if (!engine.ok()) {
      return engine;
    }
    List<Check> checks = new ArrayList<>(engine.checks());
    String portName = "Port " + port;
    if (portFree() || ComposeProject.publishesPort(docker.orElseThrow(), port)) {
      checks.add(pass(portName));
    } else {
      checks.add(fail(portName, "Something other than Pieria's containers is listening on 127.0.0.1:" + port
        + ". If it is an older native Pieria daemon, see "
        + "https://github.com/VAlux/pieria/blob/main/docs/DOCKER.md#move-an-existing-native-installation. "
        + "Otherwise stop it and run `pieria setup` again."));
    }
    return new Report(checks);
  }

  /** The checks that Docker and Compose can run Pieria, without the port: for commands that bind none. */
  public Report runEngineChecks() {
    List<Check> checks = new ArrayList<>();
    if (docker.isEmpty()) {
      checks.add(fail("Docker command", missingDocker()));
      return new Report(checks);
    }
    DockerCli cli = docker.get();
    checks.add(pass("Docker command"));

    CommandRunner.Result engine = cli.capture(List.of("version", "--format", "{{.Server.Version}}"));
    if (!engine.ok()) {
      boolean denied = engine.output().toLowerCase(Locale.ROOT).contains("permission denied");
      checks.add(fail("Docker engine", denied
        ? "Docker is installed, but this user may not use it. Add yourself to the docker group "
          + "(sudo usermod -aG docker $USER), log in again, then run `pieria setup` again."
        : "Docker is installed but not running. Start Docker Desktop or the Docker service, "
          + "then run `pieria setup` again."));
      return new Report(checks);
    }
    checks.add(pass("Docker engine"));

    String engineVersion = engine.output().strip();
    int[] engineParts = parse(engineVersion);
    if (engineParts == null || engineParts[0] < MIN_ENGINE_MAJOR) {
      checks.add(fail("Engine version", "Docker Engine " + engineVersion + " is too old. Pieria needs "
        + MIN_ENGINE_MAJOR + " or newer for loopback-only port publishing."));
      return new Report(checks);
    }
    checks.add(pass("Engine version"));

    CommandRunner.Result compose = cli.capture(List.of("compose", "version", "--short"));
    String composeVersion = compose.ok() ? compose.output().strip() : "";
    int[] composeParts = compose.ok() ? parse(composeVersion) : null;
    if (composeParts == null || compare(composeParts, MIN_COMPOSE) < 0) {
      String found = composeParts == null ? "none" : composeVersion.replaceFirst("^v", "");
      checks.add(fail("Docker Compose", "Pieria needs Docker Compose " + MIN_COMPOSE_TEXT + " or newer, found "
        + found + ". Update Docker Desktop, or install the docker-compose-plugin package."));
      return new Report(checks);
    }
    checks.add(pass("Docker Compose"));
    return new Report(checks);
  }

  private String missingDocker() {
    String install = switch (os) {
      case MAC -> "Install Docker Desktop (https://docs.docker.com/desktop/), or OrbStack or Colima";
      case WINDOWS -> "Install Docker Desktop (https://docs.docker.com/desktop/)";
      case LINUX -> "Install Docker Engine (https://docs.docker.com/engine/install/)";
    };
    return "Pieria runs in Docker, and the `docker` command was not found. " + install
      + ", then run `pieria setup` again.";
  }

  private boolean portFree() {
    try (ServerSocket socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  /** Major, minor and patch from text such as {@code 28.1.1}, {@code v2.29.1} or {@code 2.29.1-desktop.1}. */
  private static int[] parse(String version) {
    Matcher matcher = NUMBERS.matcher(version);
    if (!matcher.find()) {
      return null;
    }
    int[] parts = new int[3];
    for (int i = 0; i < 3; i++) {
      String group = matcher.group(i + 1);
      parts[i] = group == null ? 0 : Integer.parseInt(group);
    }
    return parts;
  }

  private static int compare(int[] a, int[] b) {
    for (int i = 0; i < 3; i++) {
      if (a[i] != b[i]) {
        return Integer.compare(a[i], b[i]);
      }
    }
    return 0;
  }

  private static Check pass(String name) {
    return new Check(name, true, "");
  }

  private static Check fail(String name, String detail) {
    return new Check(name, false, detail);
  }
}
