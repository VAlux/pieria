package dev.alvo.pieria.cli.command.daemon;

import dev.alvo.pieria.cli.modules.stack.ComposeTemplate;
import dev.alvo.pieria.cli.modules.stack.ManagedSettings;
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
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code pieria start | stop | restart | logs} against a fake {@code docker}. */
class LifecycleCommandTests {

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

  private void setUp(String composeText) throws IOException {
    Files.createDirectories(managed);
    Files.writeString(managed.resolve("compose.yaml"), composeText);
  }

  private FakeDocker docker(String lsJson, String url) {
    return FakeDocker.reset()
      .on("version --format*", 0, "28.1.1\n")
      .on("compose version --short", 0, "v2.29.1\n")
      .on("compose ls*", 0, lsJson)
      // The pieria project's console publishes the port, so the port check counts it as Pieria's.
      .on("ps --filter label=com.docker.compose.project=pieria --filter publish=* --quiet", 0, "3f2a\n")
      .on("compose * port console 8080", 0, url.substring("http://".length()) + "\n");
  }

  private String managedRunning() {
    return "[{\"Name\":\"pieria\",\"Status\":\"running(2)\",\"ConfigFiles\":\"" + managed.resolve("compose.yaml") + "\"}]";
  }

  /** The part of each Compose call after the project name. */
  private static List<String> composeVerbs(FakeDocker fake) {
    return fake.calls().stream().filter(call -> call.contains("--project-name pieria "))
      .map(call -> call.substring(call.indexOf("--project-name pieria ") + "--project-name pieria ".length()))
      .toList();
  }

  @Test
  void everyLifecycleCommandRefusesWithoutSetup() {
    List<Supplier<Object>> commands = List.of(
      DaemonStartCommand::new, DaemonStopCommand::new, DaemonRestartCommand::new, DaemonLogsCommand::new);
    for (Supplier<Object> command : commands) {
      FakeDocker fake = docker("[]", "http://127.0.0.1:1");

      CliRun.Captured out = CliRun.run(command.get());

      assertThat(out.code()).as(command.get().getClass().getSimpleName()).isEqualTo(1);
      assertThat(out.stderr()).contains("Pieria's containers are not managed by this CLI yet. Run `pieria setup`.");
      assertThat(composeVerbs(fake)).isEmpty();
    }
  }

  @Test
  void notSetUpMentionsAnExistingManualProject() {
    docker("[{\"Name\":\"pieria\",\"Status\":\"running(2)\",\"ConfigFiles\":\"/srv/old/compose.yaml\"}]", "http://127.0.0.1:1");

    CliRun.Captured out = CliRun.run(new DaemonStopCommand());

    assertThat(out.stderr()).contains("A pieria Compose project runs from /srv/old; `pieria setup` can take it over.");
  }

  @Test
  void startRerendersTheFileAndWaitsForHealth() throws IOException {
    setUp("stale\n");
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = docker(managedRunning(), daemon.baseUrl());

      CliRun.Captured out = CliRun.run(new DaemonStartCommand());

      assertThat(out.code()).as(out.all()).isZero();
      assertThat(Files.readString(managed.resolve("compose.yaml")))
        .isEqualTo(ComposeTemplate.embedded().render(ManagedSettings.defaults()));
      assertThat(composeVerbs(fake)).containsSubsequence("up -d --pull missing", "port console 8080");
      assertThat(out.stdout()).contains("Pieria is running: " + daemon.baseUrl() + "/console/");
    }
  }

  @Test
  void startRunsThePreflightFirst() throws IOException {
    setUp("stale\n");
    FakeDocker fake = FakeDocker.reset().on("version --format*", 1, "Cannot connect to the Docker daemon");

    CliRun.Captured out = CliRun.run(new DaemonStartCommand());

    assertThat(out.code()).isEqualTo(1);
    assertThat(out.stderr()).contains("Docker is installed but not running.");
    assertThat(composeVerbs(fake)).noneMatch(verb -> verb.startsWith("up"));
  }

  @Test
  void startChecksThePortTheConsolePublishes() throws IOException {
    setUp("x\n");
    try (java.net.ServerSocket busy = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
      int port = busy.getLocalPort();
      // Nothing of Pieria's publishes the port: another program holds it.
      FakeDocker fake = FakeDocker.reset()
        .on("version --format*", 0, "28.1.1\n")
        .on("compose version --short", 0, "v2.29.1\n")
        .on("compose * config --format json", 0, "{\"services\":{\"console\":{\"ports\":[{\"target\":8080,"
          + "\"published\":\"" + port + "\"}]}}}");

      CliRun.Captured out = CliRun.run(new DaemonStartCommand());

      assertThat(out.code()).isEqualTo(1);
      assertThat(out.stderr()).contains("listening on 127.0.0.1:" + port);
      assertThat(composeVerbs(fake)).doesNotContain("up -d --pull missing");
    }
  }

  @Test
  void stopStopsWithoutRemovingAnything() throws IOException {
    setUp("x\n");
    FakeDocker fake = docker(managedRunning(), "http://127.0.0.1:1");

    CliRun.Captured out = CliRun.run(new DaemonStopCommand());

    assertThat(out.code()).isZero();
    assertThat(composeVerbs(fake)).containsExactly("stop");
    assertThat(fake.calls()).noneMatch(call -> call.contains("down") || call.contains("volume"));
  }

  @Test
  void restartRestartsTheDaemonAndWaits() throws IOException {
    setUp("x\n");
    try (StubDaemon daemon = StubDaemon.start()) {
      FakeDocker fake = docker(managedRunning(), daemon.baseUrl())
        .on("compose * ps --all --format json", 0,
          "{\"Service\":\"console\",\"State\":\"running\",\"Health\":\"\",\"Image\":\"y:dev\"}\n");

      CliRun.Captured out = CliRun.run(new DaemonRestartCommand());

      assertThat(out.code()).as(out.all()).isZero();
      assertThat(composeVerbs(fake)).containsExactly("ps --all --format json", "restart daemon", "port console 8080");
    }
  }

  @Test
  void restartOfAStoppedStackSaysToStartIt() throws IOException {
    setUp("x\n");
    FakeDocker fake = docker(managedRunning(), "http://127.0.0.1:1")
      .on("compose * ps --all --format json", 0,
        "{\"Service\":\"daemon\",\"State\":\"exited\",\"Health\":\"\",\"Image\":\"x:dev\"}\n"
          + "{\"Service\":\"console\",\"State\":\"exited\",\"Health\":\"\",\"Image\":\"y:dev\"}\n");

    CliRun.Captured out = CliRun.run(new DaemonRestartCommand());

    assertThat(out.code()).isEqualTo(1);
    assertThat(out.stderr()).contains("Pieria's containers are stopped. Run `pieria start`.");
    assertThat(composeVerbs(fake)).doesNotContain("restart daemon");
  }

  @Test
  void logsDefaultsToTheDaemonAndTail200() throws IOException {
    setUp("x\n");
    FakeDocker fake = docker(managedRunning(), "http://127.0.0.1:1");

    CliRun.run(new DaemonLogsCommand());
    CliRun.run(new DaemonLogsCommand(), "-f", "--tail", "5", "console");

    assertThat(composeVerbs(fake)).containsExactly("logs --tail 200 daemon", "logs --follow --tail 5 console");
  }

  @Test
  void logsRejectsAnUnknownService() throws IOException {
    setUp("x\n");
    FakeDocker fake = docker(managedRunning(), "http://127.0.0.1:1");

    CliRun.Captured out = CliRun.run(new DaemonLogsCommand(), "postgres");

    assertThat(out.code()).isEqualTo(2);
    assertThat(composeVerbs(fake)).isEmpty();
  }
}
