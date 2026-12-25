package dev.alvo.pieria.cli.command.context;

import dev.alvo.pieria.cli.PieriaCli;
import dev.alvo.pieria.cli.testsupport.StubDaemon;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;

class ContextCommandTests {
  @Test
  void printsExactlyMeasuredTextAndCanExpandAsJson() {
    String answer = """
      {"text":"[own · 123456789012345678901234567890] Пам’ять 👋","tokens":21,
       "tokenBudget":42,"tokenizer":"o200k_base","pieces":[],"omissions":[]}
      """;
    try (var daemon = StubDaemon.start().stub("/context", 200, answer).stub("/context/expand", 200, answer)) {
      StringWriter out = new StringWriter();
      var cli = new CommandLine(new PieriaCli()).setOut(new PrintWriter(out));
      assertThat(cli.execute("context", "--profile", "work", "--daemon-url", daemon.baseUrl(), "--budget", "42",
        "--source", "docs", "--exclude-source", "feed", "memory")).isZero();
      assertThat(out.toString()).isEqualTo("[own · 123456789012345678901234567890] Пам’ять 👋");
      var sent = daemon.lastRequestTo("/context");
      assertThat(sent.path()).isEqualTo("/v1/profiles/work/context");
      assertThat(sent.body()).contains("\"tokenBudget\":42", "\"includeSources\":[\"docs\"]", "\"excludeSources\":[\"feed\"]");
      out.getBuffer().setLength(0);
      assertThat(cli.execute("context", "--profile", "work", "--daemon-url", daemon.baseUrl(),
        "--expand", "handle", "--json")).isZero();
      assertThat(out.toString()).contains("\"tokens\":21", "\"tokenizer\":\"o200k_base\"");
      assertThat(daemon.lastRequestTo("/context/expand").body()).contains("\"handle\":\"handle\"");
    }
  }
}
