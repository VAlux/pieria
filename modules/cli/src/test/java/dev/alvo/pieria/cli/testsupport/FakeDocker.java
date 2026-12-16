package dev.alvo.pieria.cli.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * A fake {@code docker} executable, first on the test JVM's {@code PATH} (see the {@code test} task in
 * {@code modules/cli/build.gradle.kts}). It records every call and answers from rules the test
 * registers: the first rule whose bash glob matches the joined arguments supplies the stdout and exit
 * code; an unmatched call prints nothing and exits 0.
 *
 * <p>Tests share one directory, so they must not run concurrently (the CLI suite runs sequentially).
 */
public final class FakeDocker {

  private static final String SCRIPT = """
    #!/usr/bin/env bash
    dir="$FAKE_DOCKER_DIR"
    printf '%s\\n' "$*" >> "$dir/calls.log"
    for rule in $(ls "$dir/rules" 2>/dev/null | sort -n); do
      pattern="$(sed -n 1p "$dir/rules/$rule")"
      if [[ "$*" == $pattern ]]; then
        sed -n '3,$p' "$dir/rules/$rule"
        exit "$(sed -n 2p "$dir/rules/$rule")"
      fi
    done
    exit 0
    """;

  private final Path dir;
  private int rules;

  private FakeDocker(Path dir) {
    this.dir = dir;
  }

  /** Writes the fake executable and forgets every rule and recorded call. */
  public static FakeDocker reset() {
    Path dir = directory();
    try {
      Path bin = dir.resolve("bin");
      Files.createDirectories(bin);
      Path docker = bin.resolve("docker");
      Files.writeString(docker, SCRIPT, StandardCharsets.UTF_8);
      Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwxr-xr-x"));
      Path rulesDir = dir.resolve("rules");
      if (Files.exists(rulesDir)) {
        try (Stream<Path> files = Files.walk(rulesDir)) {
          for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
            Files.delete(file);
          }
        }
      }
      Files.createDirectories(rulesDir);
      Files.deleteIfExists(dir.resolve("calls.log"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new FakeDocker(dir);
  }

  public static Path directory() {
    String value = System.getenv("FAKE_DOCKER_DIR");
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("FAKE_DOCKER_DIR is not set; run tests through Gradle.");
    }
    return Path.of(value);
  }

  /** Answer calls whose joined arguments match {@code argsGlob} (a bash glob) with this output. */
  public FakeDocker on(String argsGlob, int exitCode, String stdout) {
    rules++;
    String body = argsGlob + "\n" + exitCode + "\n" + stdout;
    try {
      Files.writeString(dir.resolve("rules").resolve(Integer.toString(rules)), body, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return this;
  }

  /** Every call so far, one entry per call, arguments joined by single spaces. */
  public List<String> calls() {
    Path log = dir.resolve("calls.log");
    try {
      return Files.exists(log) ? Files.readAllLines(log, StandardCharsets.UTF_8) : List.of();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
