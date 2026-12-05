package dev.alvo.pieria.cli.modules.daemon;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.tools.os.InstallHome;
import dev.alvo.pieria.tools.os.OsFamily;
import dev.alvo.pieria.tools.os.PowerShellQuoting;
import dev.alvo.pieria.tools.os.ServiceNames;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Starts and stops the daemon process. Hybrid: prefers an installed OS service manager (launchd on
 * macOS, systemd --user on Linux, a logon Scheduled Task on Windows) and falls back to spawning a
 * detached daemon process tracked by a PID file when no service is registered.
 *
 * <p>This class only returns outcomes; the commands own user-facing output.
 */
public final class DaemonProcessController {

  private static final String LAUNCHD_LABEL = ServiceNames.LAUNCHD_LABEL;
  private static final String SYSTEMD_UNIT = ServiceNames.SYSTEMD_UNIT;

  /**
   * Windows logon Scheduled Task registered by {@code packaging/install.ps1}. Must stay in sync with
   * that script's {@code $TaskName} default, or the CLI silently falls through to the spawn path and
   * leaves the installer's daemon running.
   */
  private static final String SCHEDULED_TASK = "PieriaDaemon";

  private final Logger log = new Logger();

  private static String launchdTarget() {
    return "gui/" + uid() + "/" + LAUNCHD_LABEL;
  }

  private static Path launchdPlist() {
    return Path.of(System.getProperty("user.home", "."), "Library", "LaunchAgents", LAUNCHD_LABEL + ".plist");
  }

  /**
   * True when the job is bootstrapped into the gui domain (regardless of whether it is running).
   */
  private static boolean launchdLoaded() {
    return run(List.of("launchctl", "print", launchdTarget())).exitCode() == 0;
  }

  private static List<String> buildSpawnCommand(Path daemon, StartOptions opts) {
    List<String> command = new ArrayList<>();
    command.add(daemon.toString());
    command.add("--pieria.daemon.host=" + opts.host());
    command.add("--pieria.daemon.port=" + opts.port());
    if (opts.runtimeDir() != null && !opts.runtimeDir().isBlank()) {
      command.add("--pieria.app-data.runtime-dir=" + opts.runtimeDir());
    }
    return command;
  }

  /**
   * Resolve the daemon executable: explicit → env → PATH → ~/.local/bin → nearby jar.
   */
  private static Optional<Path> locateDaemon(String explicit) {
    List<String> candidates = new ArrayList<>();
    if (explicit != null && !explicit.isBlank()) {
      candidates.add(explicit);
    }
    String env = System.getenv("PIERIA_DAEMON_BIN");
    if (env != null && !env.isBlank()) {
      candidates.add(env);
    }
    for (String c : candidates) {
      Path p = Path.of(c);
      if (Files.isRegularFile(p)) {
        return Optional.of(p.toAbsolutePath());
      }
    }

    boolean windows = OsFamily.detect() == OsFamily.WINDOWS;
    String exeName = windows ? "pieria-daemon.exe" : "pieria-daemon";
    Optional<Path> onPath = findOnPath(exeName);
    if (onPath.isPresent()) {
      return onPath;
    }

    for (Path p : wellKnownBinDirs(windows)) {
      Path candidate = p.resolve(exeName);
      if (Files.isRegularFile(candidate)) {
        return Optional.of(candidate.toAbsolutePath());
      }
    }
    return Optional.empty();
  }

  /**
   * Where an installer puts the binaries, for the case where PATH has not been picked up yet — on
   * Windows that is the norm, since {@code install.ps1} edits the user PATH and only new shells see
   * it. {@code ~/.local/bin} is the Unix installer's symlink dir; {@link InstallHome} covers the
   * real install root on both.
   */
  private static List<Path> wellKnownBinDirs(boolean windows) {
    Path home = Path.of(System.getProperty("user.home", "."));
    Path installRoot = InstallHome.defaultHome(System::getenv, home, windows).resolve("bin");
    return windows
      ? List.of(installRoot)
      : List.of(home.resolve(".local").resolve("bin"), installRoot);
  }

  private static Optional<Path> findOnPath(String exeName) {
    String pathEnv = System.getenv("PATH");
    if (pathEnv == null || pathEnv.isBlank()) {
      return Optional.empty();
    }
    for (String dir : pathEnv.split(java.io.File.pathSeparator)) {
      if (dir.isBlank()) {
        continue;
      }
      Path candidate = Path.of(dir, exeName);
      if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
        return Optional.of(candidate.toAbsolutePath());
      }
    }
    return Optional.empty();
  }

  private static boolean waitForExit(ProcessHandle process) {
    try {
      process.onExit().get(10, TimeUnit.SECONDS);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return !process.isAlive();
    } catch (Exception e) {
      return !process.isAlive();
    }
  }

  private static OsCommandExecutionResult run(List<String> command) {
    try {
      Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
      String output = new String(process.getInputStream().readAllBytes());
      boolean finished = process.waitFor(15, TimeUnit.SECONDS);
      if (!finished) {
        process.destroyForcibly();
        return new OsCommandExecutionResult(-1, "timed out");
      }
      return new OsCommandExecutionResult(process.exitValue(), output);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      return new OsCommandExecutionResult(-1, e.getMessage());
    }
  }

  /**
   * Numeric uid for launchd's {@code gui/<uid>} domain target. Shells out to {@code id -u}, which
   * only exists on Unix — safe because the {@link Service} switch makes this reachable from the
   * launchd cases alone.
   */
  private static String uid() {
    OsCommandExecutionResult r = run(List.of("id", "-u"));
    String value = r.output() == null ? "" : r.output().strip();
    return value.isEmpty() ? "0" : value;
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
      // best-effort cleanup
    }
  }

  public StartOutcome start(StartOptions opts) {
    Service service = detectService();
    if (service != null) {
      return startViaService(service, opts.dryRun());
    }
    return spawn(opts);
  }

  // --- OS service path -------------------------------------------------------------------------

  public StopOutcome stop(StopOptions opts) {
    Service service = detectService();
    if (service != null) {
      return stopViaService(service, opts.dryRun());
    }
    return stopSpawned(opts);
  }

  private Service detectService() {
    String home = System.getProperty("user.home", ".");
    return switch (OsFamily.detect()) {
      case MAC -> Files.exists(Path.of(home, "Library", "LaunchAgents", LAUNCHD_LABEL + ".plist"))
        ? Service.LAUNCHD : null;
      case LINUX -> Files.exists(Path.of(home, ".config", "systemd", "user", SYSTEMD_UNIT + ".service"))
        ? Service.SYSTEMD : null;
      case WINDOWS -> scheduledTaskRegistered() ? Service.SCHEDULED_TASK : null;
    };
  }

  /**
   * True when {@code install.ps1}'s logon task exists. Queried rather than inferred from a file: a
   * Scheduled Task leaves nothing on disk at a predictable path.
   */
  private static boolean scheduledTaskRegistered() {
    return run(List.of("schtasks", "/Query", "/TN", SCHEDULED_TASK)).exitCode() == 0;
  }

  private StartOutcome startViaService(Service service, boolean dryRun) {
    return switch (service) {
      case LAUNCHD -> startLaunchd(dryRun);
      case SYSTEMD -> runServiceCommands(
        "systemd --user", dryRun,
        List.of(List.of("systemctl", "--user", "start", SYSTEMD_UNIT)),
        StartedViaService::new, Failed::new);
      case SCHEDULED_TASK -> runServiceCommands(
        "scheduled task " + SCHEDULED_TASK, dryRun,
        List.of(List.of("schtasks", "/Run", "/TN", SCHEDULED_TASK)),
        StartedViaService::new, Failed::new);
    };
  }

  private StopOutcome stopViaService(Service service, boolean dryRun) {
    return switch (service) {
      case LAUNCHD -> stopLaunchd(dryRun);
      case SYSTEMD -> runServiceCommands(
        "systemd --user", dryRun,
        List.of(List.of("systemctl", "--user", "stop", SYSTEMD_UNIT)),
        StoppedViaService::new, Failed::new);
      // /End terminates the running instance; the task stays registered and fires again at logon.
      case SCHEDULED_TASK -> runServiceCommands(
        "scheduled task " + SCHEDULED_TASK, dryRun,
        List.of(List.of("schtasks", "/End", "/TN", SCHEDULED_TASK)),
        StoppedViaService::new, Failed::new);
    };
  }

  /**
   * launchd start: bootstrap the job into the gui domain if it isn't loaded yet (e.g. after a
   * {@code stop} that booted it out), then enable + kickstart. {@code bootstrap-if-missing} keeps
   * this symmetric with {@link #stopLaunchd(boolean)}, which boots the job out entirely.
   */
  private StartOutcome startLaunchd(boolean dryRun) {
    String target = launchdTarget();
    List<String> bootstrap = List.of("launchctl", "bootstrap", "gui/" + uid(), launchdPlist().toString());
    List<String> enable = List.of("launchctl", "enable", target);
    List<String> kickstart = List.of("launchctl", "kickstart", "-k", target);

    if (dryRun) {
      Stream.of(bootstrap, enable, kickstart).forEach(c -> log.info(String.join(" ", c)));
      return new StartedViaService("launchd (dry-run)");
    }
    if (!launchdLoaded()) {
      OsCommandExecutionResult r = run(bootstrap);
      if (r.exitCode() != 0) {
        return new Failed("launchd start failed: " + r.errorSummary(bootstrap));
      }
    }
    OsCommandExecutionResult enableResult = run(enable);
    if (enableResult.exitCode() != 0) {
      return new Failed("launchd start failed: " + enableResult.errorSummary(enable));
    }
    // kickstart can transiently fail with EALREADY (errno 37) when a just-issued `stop` (bootout) is
    // still tearing the previous instance down; retry briefly so `restart` is reliable on the first try.
    OsCommandExecutionResult kickResult = kickstartWithRetry(kickstart);
    if (kickResult.exitCode() != 0) {
      return new Failed("launchd start failed: " + kickResult.errorSummary(kickstart));
    }
    return new StartedViaService("launchd");
  }

  /** BSD/macOS {@code errno} 37 (EALREADY): launchd reports "operation already in progress". */
  private static final int LAUNCHCTL_EALREADY = 37;

  /**
   * Run {@code launchctl kickstart}, retrying for a few seconds while it returns {@link #LAUNCHCTL_EALREADY}
   * — the transient state where the previous instance booted out by {@code stop} has not fully exited yet.
   */
  private static OsCommandExecutionResult kickstartWithRetry(List<String> kickstart) {
    OsCommandExecutionResult r = run(kickstart);
    for (int attempt = 0; attempt < 15 && r.exitCode() == LAUNCHCTL_EALREADY; attempt++) {
      sleepQuietly(200);
      r = run(kickstart);
    }
    return r;
  }

  /**
   * launchd stop: the plist sets {@code KeepAlive{SuccessfulExit=false}}, so a bare {@code kill TERM}
   * is seen as an unsuccessful (signal) exit and launchd respawns the job immediately. {@code disable}
   * does not help — the override is only honored at bootstrap time, not when KeepAlive relaunches a
   * loaded job. {@code bootout} removes the job from the domain so it stays down; {@code start}
   * re-bootstraps it.
   */
  private StopOutcome stopLaunchd(boolean dryRun) {
    String target = launchdTarget();
    List<String> bootout = List.of("launchctl", "bootout", target);

    if (dryRun) {
      log.info(String.join(" ", bootout));
      return new StoppedViaService("launchd (dry-run)");
    }
    if (!launchdLoaded()) {
      return new NotRunning();
    }
    OsCommandExecutionResult r = run(bootout);
    if (r.exitCode() != 0) {
      return new Failed("launchd stop failed: " + r.errorSummary(bootout));
    }
    // bootout is asynchronous: it returns before launchd finishes tearing the job down. Wait for the
    // job to actually leave the domain so a following start re-bootstraps cleanly instead of racing
    // the teardown (which makes `kickstart -k` fail with EALREADY).
    awaitLaunchdUnloaded();
    return new StoppedViaService("launchd");
  }

  /** Poll until the launchd job has left the gui domain, bounded so a stuck teardown cannot hang stop. */
  private static void awaitLaunchdUnloaded() {
    for (int attempt = 0; attempt < 50 && launchdLoaded(); attempt++) {
      sleepQuietly(100);
    }
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private <T> T runServiceCommands(
    String name, boolean dryRun, List<List<String>> commands,
    java.util.function.Function<String, T> onSuccess, java.util.function.Function<String, T> onFailure) {
    if (dryRun) {
      commands.forEach(c -> log.info(String.join(" ", c)));
      return onSuccess.apply(name + " (dry-run)");
    }
    for (List<String> command : commands) {
      OsCommandExecutionResult r = run(command);
      if (r.exitCode() != 0) {
        return onFailure.apply(name + " action failed: " + r.errorSummary(command));
      }
    }
    return onSuccess.apply(name);
  }

  private StartOutcome spawn(StartOptions opts) {
    Path daemon = locateDaemon(opts.daemonBinary()).orElse(null);
    if (daemon == null) {
      boolean windows = OsFamily.detect() == OsFamily.WINDOWS;
      return new NoMechanism(
        "No Pieria service is installed and no daemon executable was found.\n"
          + (windows
          ? "Install the daemon (it lands at %LOCALAPPDATA%\\Pieria\\bin\\pieria-daemon.exe), "
          + "set %PIERIA_DAEMON_BIN%, or pass --daemon <path>."
          : "Install the daemon (it lands at ~/.local/bin/pieria-daemon), set $PIERIA_DAEMON_BIN, "
            + "or pass --daemon <path>."));
    }

    RuntimePaths paths = RuntimePaths.resolve(opts.runtimeDir());
    List<String> command = buildSpawnCommand(daemon, opts);

    if (opts.dryRun()) {
      log.info(String.join(" ", command));
      log.info("# logs → {}", paths.logsDir().resolve("pieria-daemon.out.log"));
      log.info("# pid  → {}", paths.pidFile());
      return new Spawned(-1);
    }

    Path out = paths.logsDir().resolve("pieria-daemon.out.log");
    Path err = paths.logsDir().resolve("pieria-daemon.err.log");
    try {
      Files.createDirectories(paths.runtimeDir());
      Files.createDirectories(paths.logsDir());
      return withPidLock(paths.pidFile(), () -> {
        if (Files.isRegularFile(paths.pidFile())) {
          TrackedProcess tracked = readPidFile(paths.pidFile());
          ProcessHandle running = ProcessHandle.of(tracked.pid()).filter(ProcessHandle::isAlive).orElse(null);
          if (running != null) {
            if (tracked.matches(running)) {
              return new AlreadyRunning();
            }
            if (tracked.startedAt() == null || running.info().startInstant().isEmpty()) {
              return new Failed("Cannot verify the daemon process recorded in " + paths.pidFile());
            }
          }
        }
        TrackedProcess tracked = OsFamily.detect() == OsFamily.WINDOWS
          ? spawnDetachedOnWindows(daemon, command, out, err)
          : spawnPosix(command, out, err);
        writePidFile(paths.pidFile(), tracked);
        return new Spawned(tracked.pid());
      });
    } catch (IOException | IllegalArgumentException | DateTimeParseException e) {
      return new Failed("could not spawn daemon: " + e.getMessage());
    }
  }

  private static TrackedProcess spawnPosix(List<String> command, Path out, Path err) throws IOException {
    Process process = new ProcessBuilder(command)
      .redirectOutput(out.toFile())
      .redirectError(err.toFile())
      .start();
    Instant startedAt = process.info().startInstant().orElse(null);
    if (startedAt == null) {
      process.destroy();
      throw new IOException("could not read the new daemon process's start time");
    }
    return new TrackedProcess(process.pid(), startedAt);
  }

  /**
   * Spawn a daemon that outlives the console it was started from. A plain {@code ProcessBuilder}
   * child inherits the console on Windows and is killed with it (the OS delivers
   * {@code CTRL_CLOSE_EVENT} to everything attached), and Java exposes no {@code DETACHED_PROCESS}
   * creation flag. PowerShell's {@code Start-Process} does detach, and {@code -PassThru} hands back
   * the new process so its pid can go in the PID file and {@code stopSpawned} keeps working.
   */
  private static TrackedProcess spawnDetachedOnWindows(Path daemon, List<String> command, Path out, Path err)
    throws IOException {
    String script = "$daemon = Start-Process -FilePath " + PowerShellQuoting.singleQuote(daemon.toString())
      // command[0] is the executable itself, already passed as -FilePath.
      + " -ArgumentList " + PowerShellQuoting.array(command.subList(1, command.size()))
      + " -WindowStyle Hidden"
      + " -RedirectStandardOutput " + PowerShellQuoting.singleQuote(out.toString())
      + " -RedirectStandardError " + PowerShellQuoting.singleQuote(err.toString())
      + " -PassThru; "
      + "'{0} {1}' -f $daemon.Id, ([DateTimeOffset]$daemon.StartTime).ToUnixTimeMilliseconds()";

    OsCommandExecutionResult result =
      run(List.of("powershell", "-NoProfile", "-NonInteractive", "-Command", script));
    if (result.exitCode() != 0) {
      throw new IOException("Start-Process failed: " + result.errorSummary(List.of("powershell", script)));
    }
    String identity = (result.output() == null ? "" : result.output()).lines()
      .map(String::strip)
      .filter(line -> line.matches("\\d+ \\d+"))
      .reduce((first, second) -> second)
      .orElseThrow(() -> new IOException("Start-Process returned no process identity"));
    String[] parts = identity.split(" ");
    return new TrackedProcess(Long.parseLong(parts[0]), Instant.ofEpochMilli(Long.parseLong(parts[1])));
  }

  private record TrackedProcess(long pid, Instant startedAt) {
    boolean matches(ProcessHandle process) {
      return startedAt != null && process.info().startInstant()
        .map(time -> time.toEpochMilli() == startedAt.toEpochMilli()).orElse(false);
    }
  }

  private static TrackedProcess readPidFile(Path pidFile) throws IOException {
    String[] fields = Files.readString(pidFile).strip().split("\\s+");
    long pid = Long.parseLong(fields[0]);
    if (pid <= 0 || fields.length > 2) {
      throw new IOException("invalid daemon PID file");
    }
    return new TrackedProcess(pid, fields.length == 2 ? Instant.parse(fields[1]) : null);
  }

  private static void writePidFile(Path pidFile, TrackedProcess tracked) throws IOException {
    Path staged = Files.createTempFile(pidFile.getParent(), "pieria-daemon-", ".pid");
    try {
      Files.writeString(staged, tracked.pid() + "\n" + tracked.startedAt() + "\n");
      Files.move(staged, pidFile, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      ProcessHandle.of(tracked.pid()).filter(tracked::matches).ifPresent(ProcessHandle::destroy);
      throw e;
    } finally {
      deleteQuietly(staged);
    }
  }

  @FunctionalInterface
  private interface PidAction<T> {
    T run() throws IOException;
  }

  private static <T> T withPidLock(Path pidFile, PidAction<T> action) throws IOException {
    Path lockFile = pidFile.resolveSibling(pidFile.getFileName() + ".lock");
    try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         var lock = channel.tryLock()) {
      if (lock == null) {
        throw new IOException("another daemon command is using " + pidFile);
      }
      return action.run();
    } catch (OverlappingFileLockException e) {
      throw new IOException("another daemon command is using " + pidFile, e);
    }
  }

  private StopOutcome stopSpawned(StopOptions opts) {
    RuntimePaths paths = RuntimePaths.resolve(opts.runtimeDir());
    Path pidFile = paths.pidFile();
    if (!Files.isRegularFile(pidFile)) {
      return new NotRunning();
    }

    try {
      if (opts.dryRun()) {
        return stopTracked(pidFile, true);
      }
      return withPidLock(pidFile, () -> stopTracked(pidFile, false));
    } catch (IOException | IllegalArgumentException | DateTimeParseException e) {
      return new Failed("could not read PID file " + pidFile + ": " + e.getMessage());
    }
  }

  private StopOutcome stopTracked(Path pidFile, boolean dryRun) throws IOException {
    if (!Files.isRegularFile(pidFile)) {
      return new NotRunning();
    }
    TrackedProcess tracked = readPidFile(pidFile);
    ProcessHandle process = ProcessHandle.of(tracked.pid()).filter(ProcessHandle::isAlive).orElse(null);
    if (process == null || (tracked.startedAt() != null && process.info().startInstant().isPresent()
      && !tracked.matches(process))) {
      if (!dryRun) Files.deleteIfExists(pidFile);
      return new NotRunning();
    }
    if (!tracked.matches(process)) {
      return new Failed("Cannot verify the daemon process recorded in " + pidFile);
    }

    if (dryRun) {
      log.info("kill -TERM {}", tracked.pid());
      return new StoppedPid(tracked.pid());
    }

    process.destroy();
    if (!waitForExit(process)) {
      if (Thread.currentThread().isInterrupted()) {
        return new Failed("interrupted while waiting for daemon " + tracked.pid() + " to exit");
      }
      process.destroyForcibly();
      if (!waitForExit(process)) {
        return new Failed("daemon " + tracked.pid() + " did not exit");
      }
    }
    Files.deleteIfExists(pidFile);
    return new StoppedPid(tracked.pid());
  }

  private enum Service {LAUNCHD, SYSTEMD, SCHEDULED_TASK}

  // --- Spawn fallback --------------------------------------------------------------------------

  /**
   * Discriminated start outcome.
   */
  public sealed interface StartOutcome
    permits AlreadyRunning, StartedViaService, Spawned, NoMechanism, Failed {
  }

  /**
   * Discriminated stop outcome. ({@link Failed} is shared with {@link StartOutcome}.)
   */
  public sealed interface StopOutcome permits NotRunning, StoppedViaService, StoppedPid, Failed {
  }

  /**
   * Inputs for {@link #start(StartOptions)}.
   *
   * @param daemonBinary explicit daemon binary path ({@code --daemon}); {@code null} ⇒ auto-locate
   * @param runtimeDir   explicit runtime dir ({@code --runtime-dir}); {@code null} ⇒ OS default
   * @param host         daemon bind host, forwarded to a spawned process
   * @param port         daemon bind port, forwarded to a spawned process
   * @param dryRun       print the service/spawn command instead of executing it
   */
  public record StartOptions(String daemonBinary, String runtimeDir, String host, int port, boolean dryRun) {
  }

  /**
   * Inputs for {@link #stop(StopOptions)}.
   *
   * @param runtimeDir explicit runtime dir ({@code --runtime-dir}); {@code null} ⇒ OS default
   * @param dryRun     print the stop command instead of executing it
   */
  public record StopOptions(String runtimeDir, boolean dryRun) {
  }

  /**
   * The daemon was already reachable; nothing was started.
   */
  public record AlreadyRunning() implements StartOutcome {
  }

  /**
   * Start was delegated to the installed OS service manager.
   */
  public record StartedViaService(String detail) implements StartOutcome {
  }

  // --- small process helpers -------------------------------------------------------------------

  /**
   * A new detached daemon process was spawned with the given OS pid.
   */
  public record Spawned(long pid) implements StartOutcome {
  }

  /**
   * No service is installed and no daemon executable could be located; {@code guidance} explains
   * how to fix it.
   */
  public record NoMechanism(String guidance) implements StartOutcome {
  }

  /**
   * The start/stop attempt ran but failed; {@code detail} is the cause.
   */
  public record Failed(String detail) implements StartOutcome, StopOutcome {
  }

  /**
   * Nothing to stop: no service is managing the daemon and no live PID file was found.
   */
  public record NotRunning() implements StopOutcome {
  }

  /**
   * Stop was delegated to the installed OS service manager.
   */
  public record StoppedViaService(String detail) implements StopOutcome {
  }

  /**
   * A spawned process (tracked by PID file) was signalled to stop.
   */
  public record StoppedPid(long pid) implements StopOutcome {
  }

  private record OsCommandExecutionResult(int exitCode, String output) {
    String errorSummary(List<String> command) {
      String trimmed = output == null ? "" : output.strip();
      return trimmed.isEmpty() ? ("exit " + exitCode + " from `" + String.join(" ", command) + "`") : trimmed;
    }
  }
}
