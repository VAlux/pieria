package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.cli.testsupport.FakeDocker;
import org.junit.jupiter.api.Test;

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
}
