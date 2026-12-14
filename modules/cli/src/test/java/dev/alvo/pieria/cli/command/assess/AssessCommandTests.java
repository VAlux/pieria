package dev.alvo.pieria.cli.command.assess;

import dev.alvo.pieria.cli.testsupport.StubDaemon;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code pieria assess} end to end against a {@link StubDaemon}. */
class AssessCommandTests {

  @Test
  void statusPrintsQueuedFailedAndLastAssessed() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/assessment/status", 200, "{\"queued\":1312,\"failed\":2,\"assessable\":9000,"
        + "\"lastAssessedAt\":\"2026-12-03T10:00:00Z\",\"runningTaskId\":\"t5\"}");

      Captured out = run(daemon, "status", "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("1,312 queued").contains("2 failed").contains("9,000 assessable")
        .contains("Last assessed: 2026-12-03T10:00:00Z").contains("Re-assess running: t5");
      assertThat(daemon.lastRequestTo("/assessment/status").path()).isEqualTo("/v1/profiles/p/assessment/status");
    }
  }

  @Test
  void statusSaysNeverWhenNothingWasAssessed() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/assessment/status", 200,
        "{\"queued\":0,\"failed\":0,\"assessable\":0,\"lastAssessedAt\":null,\"runningTaskId\":null}");

      Captured out = run(daemon, "status", "--profile", "p");

      assertThat(out.stdout).contains("Last assessed: never").doesNotContain("Re-assess running");
    }
  }

  @Test
  void reassessPrintsTheTaskId() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/assessment/reassess", 202, "{\"taskId\":\"t1\",\"alreadyRunning\":false,\"requeued\":7}");

      Captured out = run(daemon, "reassess", "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("t1").contains("7 re-queued").doesNotContain("already running");
      assertThat(daemon.lastRequestTo("/assessment/reassess").method()).isEqualTo("POST");
      assertThat(daemon.lastRequestTo("/tasks/t1")).isNull();
    }
  }

  @Test
  void reassessSaysWhenOneIsAlreadyRunning() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/assessment/reassess", 202, "{\"taskId\":\"t9\",\"alreadyRunning\":true,\"requeued\":0}");

      Captured out = run(daemon, "reassess", "--profile", "p");

      assertThat(out.stdout).contains("t9").contains("already running");
    }
  }

  @Test
  void waitFollowsTheTaskAndPrintsTheResult() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/assessment/reassess", 202, "{\"taskId\":\"t1\",\"alreadyRunning\":false,\"requeued\":7}");
      daemon.stub("/tasks/t1", 200,
        "{\"status\":\"SUCCEEDED\",\"result\":{\"requeued\":7,\"remaining\":2,\"cancelled\":false}}");

      Captured out = run(daemon, "reassess", "--wait", "--profile", "p");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("Done. 7 re-queued, 2 remaining.");
    }
  }

  @Test
  void waitReportsAFailedTask() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/assessment/reassess", 202, "{\"taskId\":\"t1\",\"alreadyRunning\":false,\"requeued\":7}");
      daemon.stub("/tasks/t1", 200, "{\"status\":\"FAILED\",\"errorMessage\":\"boom\"}");

      Captured out = run(daemon, "reassess", "--wait", "--profile", "p");

      assertThat(out.code).isEqualTo(1);
      assertThat(out.stderr).contains("boom");
    }
  }

  @Test
  void daemonDownExitsThree() {
    for (String sub : new String[]{"status", "reassess"}) {
      Captured out = runAt(StubDaemon.unreachableUrl(), sub, "--profile", "p");

      assertThat(out.code).isEqualTo(3);
      assertThat(out.stderr).contains("Pieria daemon is not reachable at")
        .contains("Start it with 'docker compose up -d' and re-run 'pieria assess " + sub + "'.");
    }
  }

  private Captured run(StubDaemon daemon, String... args) {
    return runAt(daemon.baseUrl(), args);
  }

  private Captured runAt(String url, String... args) {
    String[] full = new String[args.length + 2];
    System.arraycopy(args, 0, full, 0, args.length);
    full[args.length] = "--daemon-url";
    full[args.length + 1] = url;
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code;
    try {
      System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
      System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
      code = new CommandLine(new AssessCommand()).execute(full);
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }
    return new Captured(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private record Captured(int code, String stdout, String stderr) {
  }
}
