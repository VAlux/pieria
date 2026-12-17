package dev.alvo.pieria.cli.modules.stack;

import dev.alvo.pieria.cli.testsupport.TempUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;

class ManagedStackTests {

  @TempDir
  Path tmp;

  @Test
  void writeCreatesTheDirectoryWithFileAndSettings() throws IOException {
    ManagedStack stack = new ManagedStack(tmp.resolve("pieria").resolve("compose"));
    ManagedSettings settings = new ManagedSettings("mirror.example/team", null);

    assertThat(stack.isSetUp()).isFalse();
    stack.write(ComposeTemplate.embedded(), settings);

    assertThat(stack.isSetUp()).isTrue();
    assertThat(Files.readString(stack.directory().resolve("compose.yaml")))
      .isEqualTo(ComposeTemplate.embedded().render(settings));
    assertThat(stack.settings()).isEqualTo(settings);
  }

  @Test
  void adoptCopiesOnlyMissingUserFiles() throws IOException {
    Path old = Files.createDirectories(tmp.resolve("old"));
    Files.writeString(old.resolve(".env"), "PIERIA_OLLAMA_URL=http://old\n");
    Files.writeString(old.resolve("compose.override.yaml"), "services: {}\n");
    Files.writeString(old.resolve("compose.yaml"), "old file\n");
    ManagedStack stack = new ManagedStack(tmp.resolve("managed"));
    Files.createDirectories(stack.directory());
    Files.writeString(stack.directory().resolve(".env"), "MINE=1\n");

    assertThat(stack.adoptFrom(old)).containsExactly("compose.override.yaml");

    assertThat(Files.readString(stack.directory().resolve(".env"))).isEqualTo("MINE=1\n");
    assertThat(Files.readString(stack.directory().resolve("compose.override.yaml"))).isEqualTo("services: {}\n");
    assertThat(stack.directory().resolve("compose.yaml")).doesNotExist();
  }

  @Test
  void adoptFromADirectoryWithoutUserFilesCopiesNothing() throws IOException {
    Path old = Files.createDirectories(tmp.resolve("old"));

    assertThat(new ManagedStack(tmp.resolve("managed")).adoptFrom(old)).isEmpty();
  }

  @Test
  void adoptKeepsTheUsersFilePermissions() throws IOException {
    Path old = Files.createDirectories(tmp.resolve("old"));
    Path env = old.resolve(".env");
    Files.writeString(env, "SECRET=1\n");
    Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-------"));
    ManagedStack stack = new ManagedStack(tmp.resolve("managed"));

    stack.adoptFrom(old);

    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(stack.directory().resolve(".env"))))
      .isEqualTo("rw-------");
  }

  @Test
  void relativePathsInTheOverrideAreDetected() throws IOException {
    ManagedStack stack = new ManagedStack(Files.createDirectories(tmp.resolve("managed")));
    Path override = stack.directory().resolve("compose.override.yaml");

    assertThat(stack.overrideHasRelativePaths()).isFalse();
    Files.writeString(override, "services:\n  daemon:\n    volumes:\n      - /abs/repo:/repositories/x:ro\n");
    assertThat(stack.overrideHasRelativePaths()).isFalse();
    Files.writeString(override, "services:\n  daemon:\n    volumes:\n      - ./repo:/repositories/x:ro\n");
    assertThat(stack.overrideHasRelativePaths()).isTrue();
    Files.writeString(override, "services:\n  daemon:\n    volumes:\n      - type: bind\n        source: ../repo\n");
    assertThat(stack.overrideHasRelativePaths()).isTrue();
  }

  @Test
  void locateUsesTheInstallRootUnderUserHome() {
    try (TempUserHome ignored = TempUserHome.at(tmp)) {
      assertThat(ManagedStack.locate().directory()).isEqualTo(TempUserHome.managedDirectory(tmp));
    }
  }
}
