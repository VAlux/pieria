package dev.alvo.pieria.cli.modules.stack;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;

class DockerLocatorTests {

  @TempDir
  Path tmp;

  @Test
  void findsTheFirstExecutableDockerOnThePath() throws IOException {
    Path first = executable(tmp.resolve("a"), "docker");
    executable(tmp.resolve("b"), "docker");

    assertThat(DockerLocator.find(path(tmp.resolve("a"), tmp.resolve("b")), false)).contains(first);
  }

  @Test
  void skipsNonExecutableAndMissingEntries() throws IOException {
    Path plain = Files.createDirectories(tmp.resolve("plain")).resolve("docker");
    Files.writeString(plain, "not executable");
    Files.setPosixFilePermissions(plain, PosixFilePermissions.fromString("rw-r--r--"));
    Path real = executable(tmp.resolve("real"), "docker");

    assertThat(DockerLocator.find(path(tmp.resolve("missing"), tmp.resolve("plain"), tmp.resolve("real")), false))
      .contains(real);
  }

  @Test
  void looksForDockerExeOnWindows() throws IOException {
    executable(tmp.resolve("unix"), "docker");
    Path exe = executable(tmp.resolve("win"), "docker.exe");

    assertThat(DockerLocator.find(path(tmp.resolve("unix"), tmp.resolve("win")), true)).contains(exe);
  }

  @Test
  void emptyPathFindsNothing() {
    assertThat(DockerLocator.find("", false)).isEmpty();
    assertThat(DockerLocator.find(null, false)).isEmpty();
  }

  private static Path executable(Path dir, String name) throws IOException {
    Files.createDirectories(dir);
    Path file = dir.resolve(name);
    Files.writeString(file, "#!/bin/sh\n");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    return file;
  }

  private static String path(Path... dirs) {
    StringBuilder value = new StringBuilder();
    for (Path dir : dirs) {
      if (!value.isEmpty()) {
        value.append(File.pathSeparator);
      }
      value.append(dir);
    }
    return value.toString();
  }
}
