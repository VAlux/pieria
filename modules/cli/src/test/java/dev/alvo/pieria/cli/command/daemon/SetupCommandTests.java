package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.modules.stack.ComposeTemplate;
import dev.alvo.pieria.cli.testsupport.CliRun;
import dev.alvo.pieria.cli.testsupport.FakeDocker;
import dev.alvo.pieria.cli.testsupport.StubDaemon;
import dev.alvo.pieria.cli.testsupport.TempUserHome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@code pieria setup} against a fake {@code docker} and a stub daemon. */
class SetupCommandTests {

  @TempDir
  Path home;

  private TempUserHome userHome;
  private Path managed;

  @BeforeEach
  void pointUserHome() {
    userHome = TempUserHome.at(home);
    managed = TempUserHome.managedDirectory(home);
  }

  @AfterEach
  void restoreUserHome() {
    userHome.close();
  }

  private static String ls(Path dir, String status) {
    return "[{\"Name\":\"pieria\",\"Status\":\"" + status + "\",\"ConfigFiles\":\"" + dir.resolve("compose.yaml") + "\"}]";
  }

  private static String hostPort(String url) {
    return url.substring("http://".length());
  }

  /** A healthy engine whose `pieria` project is described by {@code lsJson}; the console answers at {@code url}. */
  private static FakeDocker docker(String lsJson, String images, String url) {
    return FakeDocker.reset()
      .on("version --format*", 0, "28.1.1\n")
      .on("compose version --short", 0, "v2.29.1\n")
      .on("compose ls*", 0, lsJson)
      // The pieria project's console publishes the port, so the port check counts it as Pieria's.
      .on("ps --filter label=com.docker.compose.project=pieria --filter publish=* --quiet", 0, "3f2a\n")
      .on("ps --all --filter*", 0, images)
      .on("compose * port console 8080", 0, hostPort(url) + "\n")
      .on("compose * ps --all", 0, "NAME              STATUS\npieria-daemon-1   Exited (1)\n")
      .on("compose * logs --no-color*", 0, "daemon-1  | boom: database is locked\n");
  }

  private FakeDocker managedAndRunning(StubDaemon daemon) {
    return docker(ls(managed, "running(2)"), "", daemon.baseUrl());
  }

  private static boolean consolePortFree() {
    try (ServerSocket socket = new ServerSocket()) {
      socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 8077));
      return true;
    } catch (IOException e) {
      return false;
    }
  }

  private static long count(FakeDocker fake, String fragment) {
    return fake.calls().stream().filter(call -> call.contains(fragment)).count();
  }

  @Test
  void freshSetupWritesTheFileStartsAndWaitsForHealth() throws IOException {
    assumeTrue(consolePortFree(), "port 8077 is in use on this machine");
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = docker("[]", "", daemon.baseUrl());

      CliRun.Captured out = CliRun.run(new SetupCommand());

      assertThat(out.code()).as(out.all()).isZero();
      assertThat(Files.readString(managed.resolve("compose.yaml"))).startsWith(ComposeTemplate.HEADER);
      assertThat(fake.calls()).filteredOn(call -> call.contains("--project-name pieria"))
        .extracting(call -> call.substring(call.indexOf("pieria ") + 7))
        .containsSubsequence("up -d --pull missing", "port console 8080");
      assertThat(out.stdout()).contains("Pieria is running: " + daemon.baseUrl() + "/console/")
        .contains("pieria harness install claude-code");
    }
  }

  @Test
  void setupSucceedsWhenTheModelProviderIsDown() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/pieria-health", 200, "{\"status\":\"up\",\"db\":\"up\",\"modelProvider\":\"down\"}");
      managedAndRunning(daemon);

      CliRun.Captured out = CliRun.run(new SetupCommand());

      assertThat(out.code()).as(out.all()).isZero();
      assertThat(out.all().toLowerCase(Locale.ROOT)).doesNotContain("ollama");
    }
  }

  @Test
  void rerunIsIdempotent() throws IOException {
    try (StubDaemon daemon = StubDaemon.start()) {
      managedAndRunning(daemon);
      CliRun.run(new SetupCommand());
      String first = Files.readString(managed.resolve("compose.yaml"));

      CliRun.Captured second = CliRun.run(new SetupCommand());

      assertThat(second.code()).as(second.all()).isZero();
      assertThat(Files.readString(managed.resolve("compose.yaml"))).isEqualTo(first);
      assertThat(second.all()).doesNotContain("already runs from");
    }
  }

  @Test
  void adoptionNeedsYesWithoutATerminal() throws IOException {
    Path old = Files.createDirectories(home.resolve("old"));
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = docker(ls(old, "running(2)"), "", daemon.baseUrl());

      CliRun.Captured out = CliRun.run(new SetupCommand());

      assertThat(out.code()).isEqualTo(1);
      assertThat(out.stderr()).contains("A pieria Compose project already runs from " + old
        + ". Run `pieria setup --yes` to let this CLI manage it.");
      assertThat(count(fake, " up ")).isZero();
      assertThat(managed.resolve("compose.yaml")).doesNotExist();
    }
  }

  @Test
  void adoptionWithYesCopiesUserFilesAndStarts() throws IOException {
    Path old = Files.createDirectories(home.resolve("old"));
    Files.writeString(old.resolve("compose.override.yaml"), "services: {}\n");
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = docker(ls(old, "running(2)"), "", daemon.baseUrl());

      CliRun.Captured out = CliRun.run(new SetupCommand(), "--yes");

      assertThat(out.code()).as(out.all()).isZero();
      assertThat(managed.resolve("compose.override.yaml")).hasContent("services: {}");
      assertThat(out.stdout()).contains("Copied compose.override.yaml from " + old);
      assertThat(count(fake, " up -d --pull missing")).isEqualTo(1);
    }
  }

  @Test
  void adoptionWarnsAboutRelativePathsInTheOverride() throws IOException {
    Path old = Files.createDirectories(home.resolve("old"));
    Files.writeString(old.resolve("compose.override.yaml"),
      "services:\n  daemon:\n    volumes:\n      - ./repo:/repositories/x:ro\n");
    try (StubDaemon daemon = StubDaemon.start()) {
      docker(ls(old, "running(2)"), "", daemon.baseUrl());

      CliRun.Captured out = CliRun.run(new SetupCommand(), "--yes");

      assertThat(out.all()).contains("compose.override.yaml uses relative paths, which now resolve against "
        + managed + ". Change them to absolute paths.");
    }
  }

  @Test
  void composeFailureStopsBeforeTheHealthWait() {
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = FakeDocker.reset().on("compose * up -d --pull missing", 1, "")
        .on("version --format*", 0, "28.1.1\n")
        .on("compose version --short", 0, "v2.29.1\n")
        .on("compose ls*", 0, ls(managed, "running(2)"))
        .on("ps --filter label=com.docker.compose.project=pieria --filter publish=* --quiet", 0, "3f2a\n")
        .on("compose * port console 8080", 0, hostPort(daemon.baseUrl()) + "\n");

      CliRun.Captured out = CliRun.run(new SetupCommand());

      assertThat(out.code()).isEqualTo(1);
      assertThat(out.stderr()).contains("Docker Compose could not pull or start Pieria's images (exit 1). "
        + "Check the output above, your network, and access to ghcr.io/valux.");
      assertThat(count(fake, "port console")).isZero();
    }
  }

  @Test
  void healthTimeoutPrintsEvidence() {
    String unreachable = StubDaemon.unreachableUrl();
    docker(ls(managed, "running(2)"), "", unreachable);

    CliRun.Captured out = CliRun.run(new SetupCommand(), "--timeout", "1");

    assertThat(out.code()).isEqualTo(1);
    assertThat(out.stderr()).contains("Pieria did not become healthy within 1 seconds.");
    assertThat(out.all()).contains("pieria-daemon-1   Exited (1)").contains("boom: database is locked");
  }

  @Test
  void newerContainersBlockSetupUnlessForced() {
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = docker(ls(managed, "running(2)"), "ghcr.io/valux/pieria-daemon:v99.0.0.0\n", daemon.baseUrl());

      CliRun.Captured blocked = CliRun.run(new SetupCommand(), "--image-tag", "v1.0.0.0");

      assertThat(blocked.code()).isEqualTo(1);
      assertThat(blocked.stderr()).contains("The containers run v99.0.0.0, newer than this CLI (v1.0.0.0). "
        + "Update the CLI with `pieria update --version v99.0.0.0`, or pass --force.");
      assertThat(count(fake, " up ")).isZero();

      CliRun.Captured forced = CliRun.run(new SetupCommand(), "--image-tag", "v1.0.0.0", "--force");

      assertThat(forced.code()).as(forced.all()).isZero();
      assertThat(count(fake, " up -d --pull missing")).isEqualTo(1);
    }
  }

  @Test
  void checkOnlyRunsPreflight() {
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = managedAndRunning(daemon);

      CliRun.Captured out = CliRun.run(new SetupCommand(), "--check");

      assertThat(out.code()).isZero();
      assertThat(out.stdout()).contains("✓ Docker command").contains("✓ Docker Compose").contains("✓ Port 8077");
      assertThat(count(fake, " up ")).isZero();
      assertThat(managed.resolve("compose.yaml")).doesNotExist();
    }
  }

  @Test
  void failedCheckIsPrintedWithItsFix() {
    FakeDocker.reset().on("version --format*", 1, "Cannot connect to the Docker daemon");

    CliRun.Captured check = CliRun.run(new SetupCommand(), "--check");
    CliRun.Captured setup = CliRun.run(new SetupCommand());

    assertThat(check.code()).isEqualTo(1);
    assertThat(check.stdout()).contains("✗ Docker engine: Docker is installed but not running.");
    assertThat(setup.code()).isEqualTo(1);
    assertThat(setup.stderr()).contains("Docker is installed but not running.");
  }

  @Test
  void registryAndTagOverridesPersist() throws IOException {
    try (StubDaemon daemon = StubDaemon.start()) {
      managedAndRunning(daemon);

      CliRun.Captured out = CliRun.run(new SetupCommand(), "--registry", "mirror.example/team", "--image-tag", "v1.0.0.0");

      assertThat(out.code()).as(out.all()).isZero();
      assertThat(Files.readString(managed.resolve("compose.yaml")))
        .contains("image: mirror.example/team/pieria-daemon:v1.0.0.0");
      assertThat(Files.readString(managed.resolve("managed.properties")))
        .contains("registry=mirror.example/team").contains("image-tag=v1.0.0.0");

      CliRun.Captured cleared = CliRun.run(new SetupCommand(), "--image-tag", "");

      assertThat(cleared.code()).as(cleared.all()).isZero();
      assertThat(Files.readString(managed.resolve("compose.yaml")))
        .contains("image: mirror.example/team/pieria-daemon:" + ComposeTemplate.embedded().pinnedTag());
    }
  }
}
