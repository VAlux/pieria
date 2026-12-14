package dev.alvo.pieria.cli.modules.update;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BinarySwapperTests {

  @Test
  void updatesOnlyTheCliAndItsVersion(@TempDir Path tmp) throws IOException {
    StagedDist dist = new StagedDist(tmp.resolve("staged"));
    Files.createDirectories(dist.binDir());
    Files.writeString(dist.binDir().resolve("pieria"), "new CLI");
    Files.writeString(dist.binDir().resolve("pieria-daemon"), "staged daemon");
    Files.writeString(dist.binDir().resolve("version.txt"), "v2");
    Path bin = Files.createDirectories(tmp.resolve("installed/bin"));
    Files.writeString(bin.resolve("pieria"), "old CLI");
    Files.writeString(bin.resolve("pieria-daemon"), "installed daemon");

    var platform = new TestPlatform().lockingRunningBinaries();
    new BinarySwapper(platform).swap(dist, new InstallLayout(bin));

    assertThat(bin.resolve("pieria")).hasContent("new CLI");
    assertThat(bin.resolve("pieria-daemon")).hasContent("installed daemon");
    assertThat(bin.resolve("version.txt")).hasContent("v2");
  }

  @Test
  void missingArtifactLeavesExistingCliIntact(@TempDir Path tmp) throws IOException {
    Path bin = Files.createDirectories(tmp.resolve("installed/bin"));
    Path cli = Files.writeString(bin.resolve("pieria"), "installed CLI");
    var swapper = new BinarySwapper(new TestPlatform());

    assertThatThrownBy(() -> swapper.swap(new StagedDist(tmp.resolve("missing")), new InstallLayout(bin)))
      .isInstanceOf(UpdateException.class).hasMessageContaining("missing artifact");
    assertThat(cli).hasContent("installed CLI");
  }
}
