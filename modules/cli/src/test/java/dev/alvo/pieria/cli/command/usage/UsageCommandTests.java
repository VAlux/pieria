package dev.alvo.pieria.cli.command.usage;

import dev.alvo.pieria.cli.PieriaCli;
import dev.alvo.pieria.cli.testsupport.StubDaemon;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;

class UsageCommandTests {
  private final StringWriter out = new StringWriter();
  private final StringWriter err = new StringWriter();

  private int run(StubDaemon daemon, String... args) {
    var all = new java.util.ArrayList<>(java.util.List.of(args));
    all.addAll(java.util.List.of("--profile", "work", "--daemon-url", daemon.baseUrl()));
    return new CommandLine(new PieriaCli()).setOut(new PrintWriter(out, true)).setErr(new PrintWriter(err, true)).execute(all.toArray(String[]::new));
  }

  @Test
  void showsRatesOnlyWhereSomeoneCouldReport() {
    try (var daemon = StubDaemon.start().stub("/usage", 200, """
      {"enabled":true,"since":"2026-12-30T10:00:00Z","days":7,"dropped":0,"cohorts":[],"versions":[],"versionsTruncated":false,
       "totals":[{"actor":"agent","counts":{"delivered":10,"partial":1,"opened":3,"mentionReporting":0,"mentioned":0,
        "applyReporting":6,"applied":2,"inspected":0}}]}""")) {
      assertThat(run(daemon, "usage")).isZero();
      assertThat(out.toString()).contains("delivered  10 (1 in part)", "opened     3 of 10", "mentioned  insufficient data", "used       2 of 6");
    }
  }

  @Test
  void saysWhenNothingIsCounted() {
    try (var daemon = StubDaemon.start().stub("/usage", 200,
      "{\"enabled\":false,\"days\":7,\"dropped\":0,\"totals\":[],\"cohorts\":[],\"versions\":[],\"versionsTruncated\":false}")) {
      assertThat(run(daemon, "usage")).isZero();
      assertThat(out.toString()).contains("not counted for 'work'");
    }
  }

  @Test
  void reportsPiecesByHandle() {
    try (var daemon = StubDaemon.start().stub("/usage/events", 204, "")) {
      assertThat(run(daemon, "usage", "report", "--receipt", "d1", "--applied", "h1", "--mentioned", "h2")).isZero();
      assertThat(daemon.lastRequestTo("/usage/events").body()).isEqualTo("{\"receipt\":\"d1\",\"events\":[{\"handle\":\"h1\",\"signal\":\"applied\"},"
        + "{\"handle\":\"h2\",\"signal\":\"mentioned\"}]}");
      assertThat(run(daemon, "usage", "report", "--receipt", "d1")).isEqualTo(2);
    }
  }
}
