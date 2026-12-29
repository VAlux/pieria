package dev.alvo.pieria.onboarding;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static dev.alvo.pieria.onboarding.RepositoryIdentity.normalize;
import static org.assertj.core.api.Assertions.assertThat;

class RepositoryIdentityTests {

  @Test
  void userInfoSchemeAndSuffixAreDropped() {
    assertThat(normalize("https://user:token@GitHub.com/a/B.git", "")).isEqualTo("github.com/a/B");
    assertThat(normalize("git@github.com:a/B.git", "")).isEqualTo("github.com/a/B");
    assertThat(normalize("ssh://git@github.com:22/a/B/", "")).isEqualTo("github.com/a/B");
  }

  @Test
  void aTokenWithAnAtSignOrInTheQueryIsDroppedToo() {
    assertThat(normalize("https://user:p@ss@github.com/a/b.git?token=secret", "")).isEqualTo("github.com/a/b");
  }

  @Test
  void aSubdirectoryIsItsOwnScope() {
    assertThat(normalize("git@github.com:a/b.git", "modules/x/")).isEqualTo("github.com/a/b//modules/x");
  }

  @Test
  void aLocalRemoteKeepsItsPath() {
    assertThat(normalize("/srv/git/b.git", "")).isEqualTo("/srv/git/b");
    assertThat(normalize("file:///srv/git/b.git", "")).isEqualTo("/srv/git/b");
  }

  @Test
  void aDirectoryWithoutARemoteHasNone(@TempDir Path temp) {
    assertThat(RepositoryIdentity.remote(temp)).isEmpty();
  }

  @Test
  void aSubdirectoryOfARepositoryIsReadFromGit(@TempDir Path temp) throws Exception {
    Path nested = Files.createDirectories(temp.resolve("modules/x"));
    for (String[] command : new String[][] {{"git", "init", "-q"}, {"git", "remote", "add", "origin", "https://t@example.com/a/b.git"}}) {
      assertThat(new ProcessBuilder(command).directory(temp.toFile()).start().waitFor()).isZero();
    }
    assertThat(RepositoryIdentity.remote(nested)).contains("example.com/a/b//modules/x");
    assertThat(RepositoryIdentity.remote(temp)).contains("example.com/a/b");
  }
}
