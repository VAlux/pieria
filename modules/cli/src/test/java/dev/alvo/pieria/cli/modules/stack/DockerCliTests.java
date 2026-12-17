package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.cli.testsupport.FakeDocker;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DockerCliTests {

  @Test
  void captureReturnsExitCodeAndOutput() {
    FakeDocker fake = FakeDocker.reset().on("version*", 0, "28.1.1");

    CommandRunner.Result result = DockerCli.locate().orElseThrow().capture(List.of("version", "--format", "x"));

    assertThat(result.exitCode()).isZero();
    assertThat(result.output().strip()).isEqualTo("28.1.1");
    assertThat(fake.calls()).containsExactly("version --format x");
  }

  @Test
  void streamReturnsTheExitCode() {
    FakeDocker fake = FakeDocker.reset().on("compose*", 3, "");

    int code = DockerCli.locate().orElseThrow().stream(List.of("compose", "up"));

    assertThat(code).isEqualTo(3);
    assertThat(fake.calls()).containsExactly("compose up");
  }

  @Test
  void captureGivesUpOnAHungEngine() {
    FakeDocker.reset().on("version*", 0, "28.1.1", "", 5);
    DockerCli docker = new DockerCli(DockerLocator.find(System.getenv("PATH"), false).orElseThrow(), Duration.ofSeconds(1));

    long start = System.nanoTime();
    CommandRunner.Result result = docker.capture(List.of("version"));

    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    assertThat(result.exitCode()).isEqualTo(-1);
    assertThat(result.output()).contains("did not answer within 1 seconds");
  }

  @Test
  void successfulOutputIsStdoutOnly() {
    FakeDocker.reset().on("compose ls*", 0, "[]", "WARN[0000] a warning on stderr\n", 0);

    CommandRunner.Result result = DockerCli.locate().orElseThrow().capture(List.of("compose", "ls"));

    assertThat(result.output().strip()).isEqualTo("[]");
  }

  @Test
  void failureOutputKeepsStderr() {
    FakeDocker.reset().on("version*", 1, "", "permission denied while trying to connect\n", 0);

    CommandRunner.Result result = DockerCli.locate().orElseThrow().capture(List.of("version"));

    assertThat(result.exitCode()).isEqualTo(1);
    assertThat(result.output()).contains("permission denied");
  }
}
