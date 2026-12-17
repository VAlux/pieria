package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.testsupport.CliRun;
import dev.alvo.pieria.cli.testsupport.FakeDocker;
import dev.alvo.pieria.cli.testsupport.StubDaemon;
import dev.alvo.pieria.cli.testsupport.TempUserHome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The containers section of {@code pieria status}. */
class DaemonStatusCommandTests {

  private static final String PS = """
    {"Service":"daemon","State":"running","Health":"healthy","Image":"ghcr.io/valux/pieria-daemon:v0.3.0.0"}
    {"Service":"console","State":"running","Health":"","Image":"ghcr.io/valux/pieria-console:v0.3.0.0"}
    """;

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

  private void setUp() throws IOException {
    Files.createDirectories(managed);
    Files.writeString(managed.resolve("compose.yaml"), "x\n");
  }

  @Test
  void upDaemonShowsContainersAndTags() throws IOException {
    setUp();
    FakeDocker.reset().on("compose * ps --all --format json", 0, PS);
    try (StubDaemon daemon = StubDaemon.start()) {
      CliRun.Captured out = CliRun.run(new DaemonStatusCommand(), "--daemon-url", daemon.baseUrl());

      assertThat(out.code()).isZero();
      assertThat(out.stdout()).containsSubsequence("Containers:",
        "  daemon   running (healthy)  v0.3.0.0",
        "  console  running  v0.3.0.0");
    }
  }

  @Test
  void unreachableDaemonStillShowsContainers() throws IOException {
    setUp();
    FakeDocker.reset().on("compose * ps --all --format json", 0,
      "{\"Service\":\"daemon\",\"State\":\"exited\",\"Health\":\"\",\"Image\":\"ghcr.io/valux/pieria-daemon:v0.3.0.0\"}\n");

    CliRun.Captured out = CliRun.run(new DaemonStatusCommand(), "--daemon-url", StubDaemon.unreachableUrl());

    assertThat(out.code()).isEqualTo(3);
    assertThat(out.all()).contains("  daemon   exited  v0.3.0.0").contains("Run `pieria start`.")
      .doesNotContain("docker compose up -d");
  }

  @Test
  void notSetUpSaysToRunSetup() {
    FakeDocker.reset();

    CliRun.Captured out = CliRun.run(new DaemonStatusCommand(), "--daemon-url", StubDaemon.unreachableUrl());

    assertThat(out.all()).contains("  not managed by this CLI (run `pieria setup`)").contains("Run `pieria setup`.");
  }

  @Test
  void overridesAreShown() throws IOException {
    setUp();
    Files.writeString(managed.resolve("managed.properties"), "registry=mirror.example/team\nimage-tag=v1.0.0.0\n");
    FakeDocker.reset().on("compose * ps --all --format json", 0, PS);
    try (StubDaemon daemon = StubDaemon.start()) {
      CliRun.Captured out = CliRun.run(new DaemonStatusCommand(), "--daemon-url", daemon.baseUrl());

      assertThat(out.stdout()).contains("  Registry override: mirror.example/team")
        .contains("  Image tag override: v1.0.0.0");
    }
  }

  @Test
  void containersOnAnotherReleaseAreFlagged() throws IOException {
    setUp();
    Files.writeString(managed.resolve("managed.properties"), "image-tag=v1.0.0.0\n");
    FakeDocker.reset().on("compose * ps --all --format json", 0, PS);
    try (StubDaemon daemon = StubDaemon.start()) {
      CliRun.Captured out = CliRun.run(new DaemonStatusCommand(), "--daemon-url", daemon.baseUrl());

      assertThat(out.stdout()).contains("  This CLI runs v1.0.0.0; the containers run v0.3.0.0. "
        + "Run `pieria start` to match them.");
    }
  }

  @Test
  void matchingReleaseIsNotFlagged() throws IOException {
    setUp();
    Files.writeString(managed.resolve("managed.properties"), "image-tag=v0.3.0.0\n");
    FakeDocker.reset().on("compose * ps --all --format json", 0, PS);
    try (StubDaemon daemon = StubDaemon.start()) {
      CliRun.Captured out = CliRun.run(new DaemonStatusCommand(), "--daemon-url", daemon.baseUrl());

      assertThat(out.stdout()).doesNotContain("Run `pieria start` to match them.");
    }
  }
}
