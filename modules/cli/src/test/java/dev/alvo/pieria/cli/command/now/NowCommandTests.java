package dev.alvo.pieria.cli.command.now;

import dev.alvo.pieria.cli.testsupport.StubDaemon;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code pieria now} end to end against a {@link StubDaemon}. */
class NowCommandTests {

  private static final String ITEM_1 = "{\"memoryId\":\"m1\",\"content\":\"Submit tax return to the tax office\","
    + "\"type\":\"task\",\"profile\":null,\"urgency\":\"overdue by 1 day\",\"urgent\":true,\"importance\":\"high\"}";
  private static final String ITEM_2 = "{\"memoryId\":\"m2\",\"content\":\"Pay kindergarten fee\","
    + "\"type\":\"task\",\"profile\":\"work\",\"urgency\":\"due today\",\"urgent\":true,\"importance\":\"high\"}";

  private static String now(boolean multiSpace, long waiting, long failed, String item1, String item2) {
    return "{\"asOf\":\"2026-12-03T12:00:00Z\",\"multiSpace\":" + multiSpace + ",\"waiting\":" + waiting
      + ",\"failed\":" + failed + ",\"groups\":["
      + "{\"group\":1,\"title\":\"Important and urgent\",\"count\":4,\"items\":[" + item1 + "," + item2 + "]},"
      + "{\"group\":2,\"title\":\"Important, not urgent\",\"count\":23,\"items\":[]},"
      + "{\"group\":3,\"title\":\"Urgent, not important\",\"count\":2,\"items\":[]},"
      + "{\"group\":4,\"title\":\"Neither\",\"count\":6912,\"items\":[]}]}";
  }

  @Test
  void printsTheFourGroupsInOrder() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 312, 0, ITEM_1, ITEM_2));

      Captured out = run(daemon, "--profile", "family");

      assertThat(out.code).isEqualTo(0);
      assertThat(out.stdout).contains("Now · family · as of 2026-12-03\n312 waiting for assessment\n\n");
      assertThat(out.stdout).containsSubsequence(
        "● Important and urgent (4)",
        "  overdue by 1 day   Submit tax return to the tax office",
        "  due today          Pay kindergarten fee",
        "● Important, not urgent (23)",
        "○ Urgent, not important (2)",
        "○ Neither (6,912)");
      assertThat(out.stdout).doesNotContain("could not be assessed");
      assertThat(daemon.lastRequestTo("/now").rawQuery()).isEqualTo("limit=10");
    }
  }

  @Test
  void failedLineShowsOnlyWhenSomethingFailed() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 0, 3, ITEM_1, ITEM_2));

      Captured out = run(daemon, "--profile", "family");

      assertThat(out.stdout).contains("3 could not be assessed").doesNotContain("waiting for assessment");
    }
  }

  @Test
  void longContentIsCutTo80Characters() {
    String longItem = ITEM_1.replace("Submit tax return to the tax office", "x".repeat(100));
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 0, 0, longItem, ITEM_2));

      Captured out = run(daemon, "--profile", "family");

      assertThat(out.stdout).contains("overdue by 1 day   " + "x".repeat(79) + "…\n");
    }
  }

  @Test
  void dateAsOfIsSentAsEndOfDayWithAnOffset() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 0, 0, ITEM_1, ITEM_2));

      run(daemon, "--profile", "family", "--as-of", "2026-10-01", "--limit", "3");

      String query = java.net.URLDecoder.decode(daemon.lastRequestTo("/now").rawQuery(), StandardCharsets.UTF_8);
      assertThat(query).containsPattern("asOf=2026-10-01T23:59:59[+-]\\d\\d:\\d\\d").contains("limit=3");
    }
  }

  @Test
  void fullIsoAsOfIsSentUnchanged() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 0, 0, ITEM_1, ITEM_2));

      run(daemon, "--profile", "family", "--as-of", "2026-10-01T08:00:00+02:00");

      String query = java.net.URLDecoder.decode(daemon.lastRequestTo("/now").rawQuery(), StandardCharsets.UTF_8);
      assertThat(query).contains("asOf=2026-10-01T08:00:00+02:00");
    }
  }

  @Test
  void invalidAsOfIsAUsageError() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 0, 0, ITEM_1, ITEM_2));

      Captured out = run(daemon, "--profile", "family", "--as-of", "tomorrow");

      assertThat(out.code).isEqualTo(2);
      assertThat(out.stderr).contains("--as-of");
      assertThat(daemon.requests()).isEmpty();
    }
  }

  @Test
  void ownerLabelsOnlyForSeveralSpaces() {
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(true, 0, 0, ITEM_1.replace("\"profile\":null", "\"profile\":\"family\""), ITEM_2));
      Captured several = run(daemon, "--profile", "family");
      assertThat(several.stdout).contains("Pay kindergarten fee  [work]")
        .contains("Submit tax return to the tax office  [family]");
    }
    try (StubDaemon daemon = StubDaemon.start()) {
      daemon.stub("/now", 200, now(false, 0, 0, ITEM_1, ITEM_2));
      Captured single = run(daemon, "--profile", "family");
      assertThat(single.stdout).doesNotContain("[work]");
    }
  }

  @Test
  void daemonDownExitsThree() {
    Captured out = runAt(StubDaemon.unreachableUrl(), "--profile", "family");

    assertThat(out.code).isEqualTo(3);
    assertThat(out.stderr).contains("Pieria daemon is not reachable at")
      .contains("Start it with 'docker compose up -d' and re-run 'pieria now'.");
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
      code = new CommandLine(new NowCommand()).execute(full);
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }
    return new Captured(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private record Captured(int code, String stdout, String stderr) {
  }
}
