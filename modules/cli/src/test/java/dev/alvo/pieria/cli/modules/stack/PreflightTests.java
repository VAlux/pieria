package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.testsupport.FakeDocker;
import dev.alvo.pieria.tools.os.OsFamily;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PreflightTests {

  private static FakeDocker healthy() {
    return FakeDocker.reset()
      .on("version --format*", 0, "28.1.1\n")
      .on("compose version --short", 0, "v2.29.1\n")
      .on("compose ls*", 0, "[]");
  }

  private static Preflight preflight(int port) {
    return new Preflight(DockerCli.locate(), OsFamily.LINUX, port);
  }

  private static int freePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  @Test
  void allChecksPassOnAHealthyEngine() throws IOException {
    healthy();
    int port = freePort();

    Preflight.Report report = preflight(port).run();

    assertThat(report.ok()).isTrue();
    assertThat(report.checks()).extracting(Preflight.Check::name)
      .containsExactly("Docker command", "Docker engine", "Engine version", "Docker Compose", "Port " + port);
  }

  @Test
  void missingDockerNamesTheInstallForEachPlatform() {
    assertThat(missing(OsFamily.MAC)).isEqualTo("Pieria runs in Docker, and the `docker` command was not found. "
      + "Install Docker Desktop (https://docs.docker.com/desktop/), or OrbStack or Colima, then run `pieria setup` again.");
    assertThat(missing(OsFamily.LINUX)).isEqualTo("Pieria runs in Docker, and the `docker` command was not found. "
      + "Install Docker Engine (https://docs.docker.com/engine/install/), then run `pieria setup` again.");
    assertThat(missing(OsFamily.WINDOWS)).isEqualTo("Pieria runs in Docker, and the `docker` command was not found. "
      + "Install Docker Desktop (https://docs.docker.com/desktop/), then run `pieria setup` again.");
  }

  @Test
  void engineNotRunningSaysToStartDocker() {
    FakeDocker.reset().on("version --format*", 1, "Cannot connect to the Docker daemon at unix:///var/run/docker.sock.");

    Preflight.Check failure = preflight(1).run().failure().orElseThrow();

    assertThat(failure.name()).isEqualTo("Docker engine");
    assertThat(failure.detail()).isEqualTo(
      "Docker is installed but not running. Start Docker Desktop or the Docker service, then run `pieria setup` again.");
  }

  @Test
  void permissionDeniedSaysToJoinTheDockerGroup() {
    FakeDocker.reset().on("version --format*", 1,
      "permission denied while trying to connect to the Docker daemon socket at unix:///var/run/docker.sock");

    Preflight.Check failure = preflight(1).run().failure().orElseThrow();

    assertThat(failure.detail()).isEqualTo("Docker is installed, but this user may not use it. Add yourself to the "
      + "docker group (sudo usermod -aG docker $USER), log in again, then run `pieria setup` again.");
  }

  @Test
  void oldEngineIsRefused() {
    FakeDocker fake = FakeDocker.reset().on("version --format*", 0, "27.5.0\n");

    Preflight.Check failure = preflight(1).run().failure().orElseThrow();

    assertThat(failure.detail())
      .isEqualTo("Docker Engine 27.5.0 is too old. Pieria needs 28 or newer for loopback-only port publishing.");
    assertThat(fake.calls()).noneMatch(call -> call.startsWith("compose"));
  }

  @Test
  void oldOrMissingComposeIsRefused() {
    FakeDocker.reset().on("version --format*", 0, "28.1.1\n").on("compose version --short", 0, "2.20.3\n");
    assertThat(preflight(1).run().failure().orElseThrow().detail()).isEqualTo("Pieria needs Docker Compose 2.21.0 "
      + "or newer, found 2.20.3. Update Docker Desktop, or install the docker-compose-plugin package.");

    FakeDocker.reset().on("version --format*", 0, "28.1.1\n").on("compose version --short", 1, "unknown command\n");
    assertThat(preflight(1).run().failure().orElseThrow().detail()).isEqualTo("Pieria needs Docker Compose 2.21.0 "
      + "or newer, found none. Update Docker Desktop, or install the docker-compose-plugin package.");
  }

  @Test
  void busyPortFailsUnlessAPieriaContainerPublishesIt() throws IOException {
    try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      int port = busy.getLocalPort();

      healthy();
      Preflight.Check failure = preflight(port).run().failure().orElseThrow();
      assertThat(failure.name()).isEqualTo("Port " + port);
      assertThat(failure.detail()).isEqualTo("Something other than Pieria's containers is listening on 127.0.0.1:"
        + port + ". If it is an older native Pieria daemon, see "
        + "https://github.com/VAlux/pieria/blob/main/docs/DOCKER.md#move-an-existing-native-installation. "
        + "Otherwise stop it and run `pieria setup` again.");

      FakeDocker fake = healthy()
        .on("ps --filter label=com.docker.compose.project=pieria --filter publish=" + port + " --quiet", 0, "3f2a\n");
      assertThat(preflight(port).run().ok()).isTrue();
      assertThat(fake.calls()).contains(
        "ps --filter label=com.docker.compose.project=pieria --filter publish=" + port + " --quiet");
    }
  }

  @Test
  void crashedDaemonDoesNotLockTheUserOut() throws IOException {
    try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      int port = busy.getLocalPort();
      // Compose reports a project with an exited daemon and a running console as "exited(1), running(1)".
      FakeDocker.reset()
        .on("version --format*", 0, "28.1.1\n")
        .on("compose version --short", 0, "v2.29.1\n")
        .on("compose ls*", 0, "[{\"Name\":\"pieria\",\"Status\":\"exited(1), running(1)\",\"ConfigFiles\":\"/srv/compose.yaml\"}]")
        .on("ps --filter label=com.docker.compose.project=pieria --filter publish=" + port + " --quiet", 0, "3f2a\n");

      assertThat(preflight(port).run().ok()).isTrue();
    }
  }

  @Test
  void engineChecksSkipThePort() throws IOException {
    try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      healthy();

      Preflight.Report report = preflight(busy.getLocalPort()).runEngineChecks();

      assertThat(report.ok()).isTrue();
      assertThat(report.checks()).extracting(Preflight.Check::name)
        .containsExactly("Docker command", "Docker engine", "Engine version", "Docker Compose");
    }
  }

  private static String missing(OsFamily os) {
    return new Preflight(Optional.empty(), os, 1).run().failure().orElseThrow().detail();
  }
}
