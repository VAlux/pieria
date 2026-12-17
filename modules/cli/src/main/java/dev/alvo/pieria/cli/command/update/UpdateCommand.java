package dev.alvo.pieria.cli.command.update;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.stack.ManagedStack;
import dev.alvo.pieria.cli.modules.update.BinarySource;
import dev.alvo.pieria.cli.modules.update.BinarySwapper;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.cli.modules.update.InstallLayout;
import dev.alvo.pieria.cli.modules.update.LocalDistSource;
import dev.alvo.pieria.cli.modules.update.Platform;
import dev.alvo.pieria.cli.modules.update.PlatformSupport;
import dev.alvo.pieria.cli.modules.update.ReleaseSource;
import dev.alvo.pieria.cli.modules.update.StagedDist;
import dev.alvo.pieria.cli.modules.update.UpdateException;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

@Command(name = "update", description = "Update the Pieria CLI and the containers it manages.", mixinStandardHelpOptions = true)
public final class UpdateCommand implements Callable<Integer> {

  private final Logger log = new Logger();

  @Option(names = "--version", description = "Release tag to install (default: latest).")
  String version;

  @Option(names = "--from-build", description = "Install from modules/cli/build/distributions/pieria-cli.")
  boolean fromBuild;

  @Option(names = "--from", description = "Install from a local CLI distribution directory (containing bin/).")
  Path from;

  @Option(names = "--force", description = "Reinstall even when the release version is already installed.")
  boolean force;

  @Option(names = "--no-restart", hidden = true)
  boolean noRestart;

  @Option(names = "--install-dir", description = "Install root to update (default: auto-detected).")
  Path installDir;

  @Option(names = "--dry-run", description = "Show the update without changing files.")
  boolean dryRun;

  @Option(names = "--cli-only", description = "Update only the CLI, not the containers.")
  boolean cliOnly;

  @Override
  public Integer call() {
    if (fromBuild && from != null || version != null && (fromBuild || from != null)) {
      log.error("Use only one of --from-build, --from, or --version.");
      return 64;
    }
    Platform platform = PlatformSupport.detect();
    Path local = fromBuild ? Path.of("modules", "cli", "build", "distributions", "pieria-cli") : from;
    BinarySource source = local == null ? new ReleaseSource(platform, version) : new LocalDistSource(local, platform);
    InstallLayout install = InstallLayout.resolve(System::getenv, Path.of(System.getProperty("user.home", ".")),
      platform, installDir);
    Path executable = install.binDir().resolve(platform.exeName("pieria"));

    if (dryRun) {
      log.info("Would update {} from {}.", executable, source.describe());
      if (!cliOnly && ManagedStack.locate().isSetUp()) {
        log.info("Would then run `pieria start`.");
      }
      return 0;
    }

    try (StagedDist dist = source.resolve()) {
      String oldVersion = BuildInfo.readFrom(install.binDir());
      String newVersion = BuildInfo.readFrom(dist.binDir());
      if (local == null && !force && Files.isRegularFile(executable)
          && BuildInfo.isKnown(oldVersion) && oldVersion.equals(newVersion)) {
        log.info("Already up to date ({}). Use --force to reinstall.", oldVersion);
        return 0;
      }
      new BinarySwapper(platform).swap(dist, install);
      log.info("Updated the Pieria CLI at {} ({}).", executable, newVersion);
      log.info("Restart your harness to load the updated MCP executable.");
      return cliOnly ? 0 : updateContainers(executable, newVersion);
    } catch (UpdateException e) {
      log.error("{}", e.getMessage());
      return 1;
    }
  }

  /**
   * Moves the containers to the release the new CLI carries by running the new binary's
   * {@code pieria start}: it is the one that holds the new Compose file.
   */
  private int updateContainers(Path executable, String newVersion) {
    if (!ManagedStack.locate().isSetUp()) {
      log.info("Pieria's containers are not managed by this CLI. If you run them with Docker Compose yourself, "
        + "update compose.yaml to {}.", newVersion);
      return 0;
    }
    int code;
    try {
      code = new ProcessBuilder(executable.toString(), "start").inheritIO().start().waitFor();
    } catch (IOException e) {
      code = -1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      code = -1;
    }
    if (code != 0) {
      log.error("The CLI was updated, but the containers were not. Run `pieria start` to retry.");
      return 1;
    }
    return 0;
  }
}
