package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.testsupport.FakeDocker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class ComposeProjectTests {

  private static final String DAEMON = "{\"Service\":\"daemon\",\"State\":\"running\",\"Health\":\"healthy\","
    + "\"Image\":\"ghcr.io/valux/pieria-daemon:v0.3.0.0\"}";
  private static final String CONSOLE = "{\"Service\":\"console\",\"State\":\"running\",\"Health\":\"\","
    + "\"Image\":\"ghcr.io/valux/pieria-console:v0.3.0.0\"}";

  @TempDir
  Path dir;

  private ComposeProject project() {
    return new ComposeProject(DockerCli.locate().orElseThrow(), dir);
  }

  @Test
  void everyCallNamesTheManagedDirectoryAndProject() {
    FakeDocker fake = FakeDocker.reset();

    project().stop();

    assertThat(fake.calls()).containsExactly("compose --project-directory " + dir + " --project-name pieria stop");
  }

  @Test
  void upPullsOnlyMissingImages() {
    FakeDocker fake = FakeDocker.reset();

    project().up();

    assertThat(fake.calls()).singleElement().asString().endsWith(" up -d --pull missing");
  }

  @Test
  void restartAndLogsNameTheService() {
    FakeDocker fake = FakeDocker.reset();

    project().restart("daemon");
    project().logs(true, 5, "console");
    project().logs(false, 200, "daemon");

    assertThat(fake.calls()).extracting(call -> call.substring(call.indexOf("pieria ") + 7))
      .containsExactly("restart daemon", "logs --follow --tail 5 console", "logs --tail 200 daemon");
  }

  @Test
  void containersParsesLinesArraysAndEmptyOutput() {
    FakeDocker.reset().on("compose * ps --all --format json", 0, DAEMON + "\n" + CONSOLE + "\n");
    List<ContainerState> lines = project().containers();
    FakeDocker.reset().on("compose * ps --all --format json", 0, "[" + DAEMON + "," + CONSOLE + "]");
    List<ContainerState> array = project().containers();
    FakeDocker.reset().on("compose * ps --all --format json", 0, "");
    List<ContainerState> empty = project().containers();

    assertThat(lines).extracting(ContainerState::service, ContainerState::state, ContainerState::health, ContainerState::tag)
      .containsExactly(tuple("daemon", "running", "healthy", "v0.3.0.0"), tuple("console", "running", "", "v0.3.0.0"));
    assertThat(array).isEqualTo(lines);
    assertThat(empty).isEmpty();
  }

  @Test
  void consoleUrlFollowsThePublishedPort() {
    assertThat(consoleUrlFor(0, "127.0.0.1:18077\n")).contains("http://127.0.0.1:18077");
    assertThat(consoleUrlFor(0, "0.0.0.0:8077\n")).contains("http://127.0.0.1:8077");
    assertThat(consoleUrlFor(0, "[::]:8077\n")).contains("http://127.0.0.1:8077");
    assertThat(consoleUrlFor(0, "[::1]:8077\n")).contains("http://[::1]:8077");
    assertThat(consoleUrlFor(1, "no such service\n")).isEmpty();
  }

  @Test
  void findReadsTheComposeLsEntryNamedPieria() {
    FakeDocker.reset().on("compose ls --all --format json", 0,
      "[{\"Name\":\"other\",\"Status\":\"running(1)\",\"ConfigFiles\":\"/x/compose.yaml\"},"
        + "{\"Name\":\"pieria\",\"Status\":\"running(2)\","
        + "\"ConfigFiles\":\"/srv/pieria/compose.yaml,/srv/pieria/compose.override.yaml\"}]");

    ExistingProject found = ComposeProject.find(DockerCli.locate().orElseThrow()).orElseThrow();

    assertThat(found.directory()).isEqualTo(Path.of("/srv/pieria"));
    assertThat(found.configFiles()).hasSize(2);
    assertThat(found.running()).isTrue();
    assertThat(found.managedBy(Path.of("/srv/pieria"))).isTrue();
    assertThat(found.managedBy(Path.of("/elsewhere"))).isFalse();
  }

  @Test
  void findIgnoresWarningsOnStderr() {
    FakeDocker.reset().on("compose ls --all --format json", 0,
      "[{\"Name\":\"pieria\",\"Status\":\"running(2)\",\"ConfigFiles\":\"/srv/pieria/compose.yaml\"}]",
      "WARN[0000] The \"X\" variable is not set. Defaulting to a blank string.\n", 0);

    assertThat(ComposeProject.find(DockerCli.locate().orElseThrow())).isPresent();
  }

  @Test
  void stoppedProjectIsFoundButNotRunning() {
    FakeDocker.reset().on("compose ls --all --format json", 0,
      "[{\"Name\":\"pieria\",\"Status\":\"exited(2)\",\"ConfigFiles\":\"/srv/pieria/compose.yaml\"}]");

    ExistingProject found = ComposeProject.find(DockerCli.locate().orElseThrow()).orElseThrow();

    assertThat(found.running()).isFalse();
  }

  @Test
  void findIsEmptyWithoutAPieriaProjectOrWhenLsFails() {
    FakeDocker.reset().on("compose ls --all --format json", 0, "[{\"Name\":\"other\",\"Status\":\"running(1)\"}]");
    assertThat(ComposeProject.find(DockerCli.locate().orElseThrow())).isEmpty();

    FakeDocker.reset().on("compose ls --all --format json", 0, "[]");
    assertThat(ComposeProject.find(DockerCli.locate().orElseThrow())).isEmpty();

    FakeDocker.reset().on("compose ls*", 1, "unknown command");
    assertThat(ComposeProject.find(DockerCli.locate().orElseThrow())).isEmpty();
  }

  @Test
  void projectImagesNeedNoComposeFile() {
    FakeDocker fake = FakeDocker.reset().on("ps --all --filter label=com.docker.compose.project=pieria*", 0,
      "ghcr.io/valux/pieria-daemon:v0.3.0.0\nghcr.io/valux/pieria-console:v0.3.0.0\n");

    assertThat(ComposeProject.projectImages(DockerCli.locate().orElseThrow()))
      .containsExactly("ghcr.io/valux/pieria-daemon:v0.3.0.0", "ghcr.io/valux/pieria-console:v0.3.0.0");
    assertThat(fake.calls()).containsExactly(
      "ps --all --filter label=com.docker.compose.project=pieria --format {{.Image}}");
  }

  @Test
  void configuredConsolePortReadsTheMergedConfig() {
    FakeDocker.reset().on("compose * config --format json", 0, "{\"services\":{"
      + "\"daemon\":{\"image\":\"x\"},"
      + "\"console\":{\"ports\":[{\"mode\":\"ingress\",\"host_ip\":\"127.0.0.1\",\"target\":8080,"
      + "\"published\":\"18077\",\"protocol\":\"tcp\"}]}}}");

    assertThat(project().configuredConsolePort()).hasValue(18077);
  }

  @Test
  void configuredConsolePortIsEmptyWhenConfigFailsOrPublishesNothing() {
    FakeDocker.reset().on("compose * config --format json", 1, "no configuration file provided");
    assertThat(project().configuredConsolePort()).isEmpty();

    FakeDocker.reset().on("compose * config --format json", 0, "{\"services\":{\"console\":{}}}");
    assertThat(project().configuredConsolePort()).isEmpty();
  }

  @Test
  void publishesPortAsksForTheProjectsContainersOnThatPort() {
    FakeDocker fake = FakeDocker.reset()
      .on("ps --filter label=com.docker.compose.project=pieria --filter publish=8077 --quiet", 0, "3f2a\n");
    DockerCli docker = DockerCli.locate().orElseThrow();

    assertThat(ComposeProject.publishesPort(docker, 8077)).isTrue();
    assertThat(ComposeProject.publishesPort(docker, 9000)).isFalse();
    assertThat(fake.calls()).hasSize(2);
  }

  private Optional<String> consoleUrlFor(int exit, String output) {
    FakeDocker.reset().on("compose * port console 8080", exit, output);
    return project().consoleUrl();
  }
}
