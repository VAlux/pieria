package dev.alvo.pieria.mapping;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class WorktreeTests {
  @Test
  void everyCheckoutHasItsOwnOpaqueId(@TempDir Path temp) throws IOException {
    Path main = Files.createDirectories(temp.resolve("main/.git")).getParent();
    Path linked = Files.createDirectories(temp.resolve("linked/src/deep")).getParent().getParent();
    Files.writeString(linked.resolve(".git"), "gitdir: ../main/.git/worktrees/linked");

    String id = Worktree.id(main).orElseThrow();
    assertThat(id).matches("[0-9a-f]{32}");
    assertThat(Worktree.id(linked.resolve("src/deep"))).isEqualTo(Worktree.id(linked)).isPresent().isNotEqualTo(Worktree.id(main));
    assertThat(Worktree.id(temp.resolve("missing"))).isEmpty();
  }
}
