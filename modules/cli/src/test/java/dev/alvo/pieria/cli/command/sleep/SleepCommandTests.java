package dev.alvo.pieria.cli.command.sleep;

import dev.alvo.pieria.cli.testsupport.StubDaemon;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises {@code pieria sleep} end-to-end against a {@link StubDaemon}, driving the real
 * {@code SleepClient} and task polling through {@code --daemon-url}. Network-free (loopback only).
 */
class SleepCommandTests {

  private static final String STARTED = "{\"taskId\":\"t1\",\"alreadyRunning\":false}";

  @Test
  void runsAndPrintsTheSummary() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"SUCCEEDED\",\"result\":{\"memoriesSlept\":3,"
        + "\"graph\":{\"adopted\":2},\"contradictions\":{\"replaced\":1,\"corrected\":0},"
        + "\"clusters\":{\"state\":\"completed\"}}}");

      Captured out = run(daemon, "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout)
        .contains("Sleeping profile 'p'…")
        .contains("Done. Slept 3 memories: 2 linked into the graph, 1 contradiction(s) resolved, clusters completed.");
      assertThat(daemon.lastRequestTo("/sleep/async").method()).isEqualTo("POST");
      assertThat(daemon.lastRequestTo("/sleep/async").path()).isEqualTo("/v1/profiles/p/sleep/async");
    }
  }

  @Test
  void singleMemoryAndSkippedClusters() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"SUCCEEDED\",\"result\":{\"memoriesSlept\":1,"
        + "\"graph\":{\"adopted\":0},\"contradictions\":{\"replaced\":1,\"corrected\":2},"
        + "\"clusters\":{\"state\":null}}}");

      Captured out = run(daemon, "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout)
        .contains("Done. Slept 1 memory: 0 linked into the graph, 3 contradiction(s) resolved, clusters skipped.");
    }
  }

  @Test
  void nothingToSleepSaysSo() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"SUCCEEDED\",\"result\":{\"memoriesSlept\":0}}");

      Captured out = run(daemon, "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("Done. Nothing to sleep.");
    }
  }

  @Test
  void limitIsSentAsQueryParameter() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"SUCCEEDED\",\"result\":{\"memoriesSlept\":0}}");

      Captured out = run(daemon, "--profile", "p", "--limit", "200");

      assertThat(out.code).isEqualTo(0);
      assertThat(daemon.lastRequestTo("/sleep/async").rawQuery()).contains("limit=200");
    }
  }

  @Test
  void noLimitSendsNoQuery() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"SUCCEEDED\",\"result\":{\"memoriesSlept\":0}}");

      run(daemon, "--profile", "p");

      assertThat(daemon.lastRequestTo("/sleep/async").rawQuery()).isNull();
    }
  }

  @Test
  void conflictFollowsTheRunningTask() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 409, "{\"taskId\":\"t9\",\"alreadyRunning\":true}");
      daemon.stub("/tasks/t9", 200, "{\"status\":\"SUCCEEDED\",\"result\":{\"memoriesSlept\":2,"
        + "\"graph\":{\"adopted\":1},\"contradictions\":{\"replaced\":0,\"corrected\":0},"
        + "\"clusters\":{\"state\":\"completed\"}}}");

      Captured out = run(daemon, "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout)
        .contains("A sleep is already running for 'p'; following it…")
        .contains("Done. Slept 2 memories");
      assertThat(daemon.lastRequestTo("/tasks/t9")).isNotNull();
    }
  }

  @Test
  void dryRunPrintsStatusWithoutStarting() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep", 200, "{\"neverSlept\":5,\"neverSleptCounted\":4,\"autoEnabled\":true,\"budget\":200,"
        + "\"due\":false,\"notDueReason\":\"below-min-new\",\"lastRun\":{\"id\":\"r1\",\"trigger\":\"auto\","
        + "\"startedAt\":\"2026-11-30T10:00:00Z\",\"state\":\"succeeded\",\"memoriesSlept\":7,\"wokeEarly\":false}}");

      Captured out = run(daemon, "--profile", "p", "--dry-run", "--limit", "3");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout)
        .contains("Profile 'p' has 5 memories that never slept; a run would cover 3.")
        .contains("Automatic sleep: not due (below-min-new).")
        .contains("Last sleep: 2026-11-30T10:00:00Z (succeeded, 7 memories).");
      assertThat(daemon.requests()).noneMatch(r -> r.method().equals("POST"));
    }
  }

  @Test
  void dryRunWithoutLimitCoversEverythingAndOmitsAbsentLastRun() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep", 200, "{\"neverSlept\":1,\"neverSleptCounted\":1,\"autoEnabled\":false,\"budget\":200,"
        + "\"due\":false,\"notDueReason\":\"auto-off\",\"lastRun\":null}");

      Captured out = run(daemon, "--profile", "p", "--dry-run");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("Profile 'p' has 1 memory that never slept; a run would cover 1.");
      assertThat(out.stdout).contains("Automatic sleep: not due (auto-off).");
      assertThat(out.stdout).doesNotContain("Last sleep");
    }
  }

  @Test
  void dryRunSaysWhenAnAutomaticSleepIsDue() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep", 200, "{\"neverSlept\":40,\"neverSleptCounted\":30,\"autoEnabled\":true,\"budget\":500,"
        + "\"due\":true,\"notDueReason\":null,\"lastRun\":null}");

      Captured out = run(daemon, "--profile", "p", "--dry-run");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("Automatic sleep: due.").doesNotContain("not due");
    }
  }

  @Test
  void modelUnavailableExits4() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"FAILED\",\"errorKind\":\"model-unavailable\","
        + "\"errorMessage\":\"connection refused\"}");

      Captured out = run(daemon, "--profile", "p");

      assertThat(out.code).isEqualTo(4);
      assertThat(out.stderr).contains("model provider is unreachable").contains("connection refused");
    }
  }

  @Test
  void otherTaskFailureExits1() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/sleep/async", 202, STARTED);
      daemon.stub("/tasks/t1", 200, "{\"status\":\"FAILED\",\"errorKind\":\"internal\",\"errorMessage\":\"boom\"}");

      Captured out = run(daemon, "--profile", "p");

      assertThat(out.code).isEqualTo(1);
      assertThat(out.stderr).contains("Sleep failed").contains("boom");
    }
  }

  @Test
  void exitsWithCode3WhenDaemonUnreachable() {
    PrintStream originalErr = System.err;
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code;
    try {
      System.setErr(new PrintStream(err));
      code = new CommandLine(new SleepCommand())
        .execute("--profile", "p", "--daemon-url", StubDaemon.unreachableUrl());
    } finally {
      System.setErr(originalErr);
    }

    assertThat(code).isEqualTo(3);
    assertThat(err.toString(StandardCharsets.UTF_8)).contains("not reachable");
  }

  private Captured run(StubDaemon daemon, String... args) {
    String[] full = new String[args.length + 2];
    System.arraycopy(args, 0, full, 0, args.length);
    full[args.length] = "--daemon-url";
    full[args.length + 1] = daemon.baseUrl();
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code;
    try {
      System.setOut(new PrintStream(out));
      System.setErr(new PrintStream(err));
      code = new CommandLine(new SleepCommand()).execute(full);
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }
    return new Captured(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private record Captured(int code, String stdout, String stderr) {
  }
}
