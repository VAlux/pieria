package dev.alvo.pieria.cli.command.update;

import dev.alvo.pieria.cli.testsupport.CliRun;
import dev.alvo.pieria.cli.testsupport.TempUserHome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code pieria update} from a local distribution whose {@code pieria} is a script recording how it
 * was run, so the test sees whether the new binary was asked to start the containers.
 */
class UpdateCommandTests {

  @TempDir
  Path tmp;

  private TempUserHome userHome;
  private Path dist;
  private Path install;
  private Path marker;
  private Path exitCode;

  @BeforeEach
  void prepare() throws IOException {
    userHome = TempUserHome.at(tmp.resolve("home"));
    marker = tmp.resolve("marker.log");
    exitCode = tmp.resolve("exit-code");
    dist = tmp.resolve("dist");
    install = tmp.resolve("install");
    Path bin = Files.createDirectories(dist.resolve("bin"));
    Path script = bin.resolve("pieria");
    Files.writeString(script, "#!/bin/sh\nprintf '%s\\n' \"$*\" >> '" + marker + "'\n"
      + "exit $(cat '" + exitCode + "' 2>/dev/null || echo 0)\n");
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    Files.writeString(bin.resolve("version.txt"), "v9.9.9.9\n");
  }

  @AfterEach
  void restore() {
    userHome.close();
  }

  private void manageStack() throws IOException {
    Path managed = TempUserHome.managedDirectory(tmp.resolve("home"));
    Files.createDirectories(managed);
    Files.writeString(managed.resolve("compose.yaml"), "x\n");
  }

  private CliRun.Captured update(String... extra) {
    String[] args = new String[extra.length + 4];
    args[0] = "--from";
    args[1] = dist.toString();
    args[2] = "--install-dir";
    args[3] = install.toString();
    System.arraycopy(extra, 0, args, 4, extra.length);
    return CliRun.run(new UpdateCommand(), args);
  }

  @Test
  void updateStartsTheNewBinaryWhenTheStackIsManaged() throws IOException {
    manageStack();

    CliRun.Captured out = update();

    assertThat(out.code()).as(out.all()).isZero();
    assertThat(Files.readAllLines(marker)).containsExactly("start");
  }

  @Test
  void cliOnlySkipsTheContainers() throws IOException {
    manageStack();

    CliRun.Captured out = update("--cli-only");

    assertThat(out.code()).as(out.all()).isZero();
    assertThat(marker).doesNotExist();
    assertThat(install.resolve("bin").resolve("pieria")).exists();
  }

  @Test
  void unmanagedStackGetsTheManualHint() {
    CliRun.Captured out = update();

    assertThat(out.code()).as(out.all()).isZero();
    assertThat(marker).doesNotExist();
    assertThat(out.stdout()).contains("Pieria's containers are not managed by this CLI. If you run them with "
      + "Docker Compose yourself, update compose.yaml to v9.9.9.9.");
  }

  @Test
  void failedStartKeepsTheNewCliAndReportsIt() throws IOException {
    manageStack();
    Files.writeString(exitCode, "1\n");

    CliRun.Captured out = update();

    assertThat(out.code()).isEqualTo(1);
    assertThat(out.stderr()).contains("The CLI was updated, but the containers were not. Run `pieria start` to retry.");
    assertThat(Files.readString(install.resolve("bin").resolve("version.txt")).strip()).isEqualTo("v9.9.9.9");
  }

  @Test
  void dryRunSaysItWouldStartTheContainers() throws IOException {
    manageStack();

    CliRun.Captured out = update("--dry-run");

    assertThat(out.stdout()).contains("Would then run `pieria start`.");
    assertThat(marker).doesNotExist();
  }
}
