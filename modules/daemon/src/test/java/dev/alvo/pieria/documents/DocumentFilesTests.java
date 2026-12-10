package dev.alvo.pieria.documents;

import dev.alvo.pieria.config.AppDataPathResolver;
import dev.alvo.pieria.config.AppDataProperties;
import dev.alvo.pieria.config.PieriaProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentFilesTests {

  private static final String PROFILE = "0123456789abcdef0123456789abcdef";
  private static final String DOC = "fedcba9876543210fedcba9876543210";

  @TempDir
  Path root;

  private DocumentFiles files;

  @BeforeEach
  void setUp() {
    String dir = root.toString();
    files = new DocumentFiles(new AppDataPathResolver(new AppDataProperties(dir, dir, dir, dir, dir),
      new PieriaProperties(null, null, null, null, null, null, null)));
  }

  @Test
  void writeIsAtomicAndReadable() throws IOException {
    files.write(PROFILE, DOC, new byte[] {1, 2, 3});

    assertThat(files.exists(PROFILE, DOC)).isTrue();
    assertThat(files.read(PROFILE, DOC)).containsExactly(1, 2, 3);
    try (Stream<Path> list = Files.list(root.resolve("documents").resolve(PROFILE))) {
      assertThat(list.map(p -> p.getFileName().toString())).containsExactly(DOC);
    }

    files.write(PROFILE, DOC, new byte[] {9});
    assertThat(files.read(PROFILE, DOC)).containsExactly(9);
  }

  @Test
  void deleteRemovesOneOriginalAndToleratesAbsence() {
    files.write(PROFILE, DOC, new byte[] {1});

    files.delete(PROFILE, DOC);
    files.delete(PROFILE, DOC);

    assertThat(files.exists(PROFILE, DOC)).isFalse();
  }

  @Test
  void deleteProfileRemovesTheFolder() {
    files.write(PROFILE, DOC, new byte[] {1});
    files.write(PROFILE, "00000000000000000000000000000001", new byte[] {2});

    files.deleteProfile(PROFILE);

    assertThat(root.resolve("documents").resolve(PROFILE)).doesNotExist();
    files.deleteProfile(PROFILE);
  }

  @Test
  void unsafeIdsNeverReachThePath() {
    assertThatThrownBy(() -> files.write("..", DOC, new byte[0])).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> files.write(PROFILE, "../../x", new byte[0])).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> files.read(PROFILE, "a/b")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> files.exists(PROFILE, "a\\b")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> files.delete("", DOC)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> files.deleteProfile("../x")).isInstanceOf(IllegalArgumentException.class);
  }
}
