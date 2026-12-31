package dev.alvo.pieria.cli.command.context;

import dev.alvo.pieria.cli.PieriaCli;
import dev.alvo.pieria.cli.testsupport.StubDaemon;
import dev.alvo.pieria.mapping.Worktree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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

  @Test
  void describesTheWorkFromTheCommandAlone() {
    try (var daemon = StubDaemon.start().stub("/context", 200, "{\"text\":\"\",\"tokens\":0,\"tokenBudget\":1,\"pieces\":[],\"omissions\":[]}")) {
      var err = new StringWriter();
      var cli = new CommandLine(new PieriaCli()).setOut(new PrintWriter(new StringWriter())).setErr(new PrintWriter(err));
      assertThat(cli.execute("context", "--profile", "work", "--daemon-url", daemon.baseUrl(), "--command", "./gradlew :daemon:test",
        "--failure", "test.failed", "--stack", "java", "why")).isZero();
      assertThat(daemon.lastRequestTo("/context").body()).contains("\"commandSignature\":\"gradlew-daemon-test\"",
        "\"module\":\"daemon\"", "\"stack\":[\"gradle\",\"java\"]", "\"failure\":\"test.failed\"");
      assertThat(cli.execute("context", "--profile", "work", "--daemon-url", daemon.baseUrl(), "--failure", "test.failed", "why")).isEqualTo(2);
      assertThat(err.toString()).contains("need --command");
    }
  }

  private static final String CLAIMED = """
    {"text":"[own · 1] Decision","tokens":5,"tokenBudget":42,"tokenizer":"o200k_base","pieces":[],"omissions":[],"deliveryId":"d1"}
    """;

  private static int unseen(StubDaemon daemon, Path dir, Writer out, Writer err, String... extra) {
    var args = new ArrayList<>(List.of("context", "--profile", "work", "--daemon-url", daemon.baseUrl(),
      "--project-dir", dir.toString(), "--delivery", "unseen", "--session", "s1", "decision"));
    args.addAll(List.of(extra));
    return new CommandLine(new PieriaCli()).setOut(new PrintWriter(out)).setErr(new PrintWriter(err))
      .execute(args.toArray(String[]::new));
  }

  @Test
  void acknowledgesOnlyAfterPrintingAndNamesTheWorktree(@TempDir Path dir) throws IOException {
    Files.createDirectory(dir.resolve(".git"));
    Path nested = Files.createDirectory(dir.resolve("src"));
    try (var daemon = StubDaemon.start().stub("/context", 200, CLAIMED)) {
      StringWriter out = new StringWriter();
      assertThat(unseen(daemon, nested, out, new StringWriter(), "--generation", "w1", "--subagent", "a1")).isZero();
      assertThat(out.toString()).isEqualTo("[own · 1] Decision");
      assertThat(daemon.lastRequestTo("/context").body()).contains("\"delivery\":\"unseen\"", "\"sessionId\":\"s1\"",
        "\"generation\":\"w1\"", "\"subagent\":\"a1\"", "\"worktree\":\"" + Worktree.id(dir).orElseThrow() + "\"");
      assertThat(daemon.requests()).extracting(r -> r.method() + " " + r.path())
        .endsWith("POST /v1/profiles/work/context/deliveries/d1/ack");
    }
  }

  @Test
  void releasesTheClaimWhenTheTextCannotBePrinted(@TempDir Path dir) {
    Writer broken = new Writer() {
      @Override public void write(char[] buffer, int offset, int length) throws IOException { throw new IOException("closed"); }
      @Override public void flush() { }
      @Override public void close() { }
    };
    try (var daemon = StubDaemon.start().stub("/context", 200, CLAIMED)) {
      assertThat(unseen(daemon, dir, broken, new StringWriter(), "--generation", "w1")).isEqualTo(1);
      assertThat(daemon.requests()).extracting(r -> r.method() + " " + r.path())
        .endsWith("DELETE /v1/profiles/work/context/deliveries/d1");
    }
  }

  @Test
  void aLostAcknowledgementIsNotAFailureAndAnEmptyAnswerIsExplained(@TempDir Path dir) {
    try (var daemon = StubDaemon.start().stub("/context", 200, CLAIMED).stub("/ack", 500, "{}")) {
      assertThat(unseen(daemon, dir, new StringWriter(), new StringWriter(), "--generation", "w1")).isZero();
      daemon.stub("/context", 200, """
        {"text":"","tokens":0,"tokenBudget":42,"tokenizer":"o200k_base","pieces":[],"omissions":[],
         "deliveryStatus":"pending_delivery","retryAfterSeconds":12}
        """);
      StringWriter out = new StringWriter(), err = new StringWriter();
      assertThat(unseen(daemon, dir, out, err, "--generation", "w1")).isZero();
      assertThat(out.toString()).isEmpty();
      assertThat(err.toString()).contains("12 s");
    }
  }

  @Test
  void unseenNeedsAWindowBeforeAnyRequest(@TempDir Path dir) {
    try (var daemon = StubDaemon.start()) {
      StringWriter err = new StringWriter();
      assertThat(unseen(daemon, dir, new StringWriter(), err)).isEqualTo(2);
      assertThat(err.toString()).contains("--generation");
      assertThat(daemon.requests()).isEmpty();
    }
  }

  @Test
  void printsAReceiptOnlyForAMeasuredAnswer() {
    var err = new StringWriter();
    var cli = new CommandLine(new PieriaCli()).setOut(new PrintWriter(new StringWriter())).setErr(new PrintWriter(err));
    try (var daemon = StubDaemon.start().stub("/context", 200, CLAIMED.replace("\"deliveryId\"", "\"measured\":true,\"deliveryId\""))) {
      assertThat(cli.execute("context", "--profile", "work", "--daemon-url", daemon.baseUrl(), "--usage", "--run", "run-0001", "why")).isZero();
      assertThat(daemon.lastRequestTo("/context").body()).contains("\"usage\":{\"run\":\"run-0001\",\"reports\":[\"mentioned\",\"applied\"]}");
      assertThat(daemon.requests().getLast().path()).endsWith("/deliveries/d1/ack");
      assertThat(err.toString().strip()).isEqualTo("Usage receipt: d1");
    }
    err.getBuffer().setLength(0);
    try (var daemon = StubDaemon.start().stub("/context", 200, "{\"text\":\"\",\"tokens\":0,\"tokenBudget\":1,\"pieces\":[],\"omissions\":[]}")) {
      assertThat(cli.execute("context", "--profile", "work", "--daemon-url", daemon.baseUrl(), "--usage", "why")).isZero();
      assertThat(err.toString()).isEmpty();
    }
    assertThat(cli.execute("context", "--profile", "work", "--run", "run-0001", "why")).isEqualTo(2);
  }

  private static final String REPOSITORY = "0123456789abcdef0123456789abcdef";

  private record Ran(int exit, String out, String err) {
  }

  private static Ran places(StubDaemon daemon, Path root, Path from, String... extra) {
    daemon.stub("/context", 200, CLAIMED.replace(",\"deliveryId\":\"d1\"", "")).stub("/code/repositories", 200,
      "{\"repositories\":[{\"repositoryId\":\"" + REPOSITORY + "\",\"root\":\"" + root + "\"}]}");
    var args = new ArrayList<>(List.of("context", "--profile", "work", "--daemon-url", daemon.baseUrl(), "--project-dir", from.toString()));
    args.addAll(List.of(extra));
    StringWriter out = new StringWriter(), err = new StringWriter();
    int exit = new CommandLine(new PieriaCli()).setOut(new PrintWriter(out)).setErr(new PrintWriter(err)).execute(args.toArray(String[]::new));
    return new Ran(exit, out.toString(), err.toString());
  }

  @Test
  void pathsAreSentAsTheCheckoutKnowsThem(@TempDir Path temp) throws IOException {
    Path root = Files.createDirectory(temp.resolve("repo")).toRealPath();
    Path nested = Files.createDirectories(root.resolve("app/my src"));
    Path outside = Files.writeString(temp.resolve("secret.txt"), "");
    Files.createSymbolicLink(nested.resolve("escape"), outside);
    try (var daemon = StubDaemon.start()) {
      assertThat(places(daemon, root, nested, "--path", "New.java", "--path", "..").exit()).isZero();
      assertThat(daemon.lastRequestTo("/context").body())
        .contains("\"paths\":[\"app/my src/New.java\",\"app\"]", "\"repositoryId\":\"" + REPOSITORY + "\"").doesNotContain("query", "mode");
      assertThat(places(daemon, root, nested, "why", "--path", "New.java").exit()).isZero();
      assertThat(daemon.lastRequestTo("/context").body()).contains("\"query\":\"why\"");
      int before = daemon.requests().size();
      for (String path : List.of("../../../secret.txt", "escape", outside.toString(), root.toString())) {
        Ran ran = places(daemon, root, nested, "--path", path);
        assertThat(ran.exit()).as(path).isEqualTo(2);
        assertThat(ran.err()).contains("is not inside");
      }
      assertThat(daemon.requests().subList(before, daemon.requests().size())).noneMatch(r -> r.path().endsWith("/context"));
      assertThat(places(daemon, root, nested, "--expand", "h", "--path", "x").exit()).isEqualTo(2);
      assertThat(places(daemon, root, nested, "why", "--repository", REPOSITORY).exit()).isEqualTo(2);
    }
  }

  @Test
  void changedMeansTrackedFilesThatDifferFromTheLastCommit(@TempDir Path temp) throws Exception {
    Path root = temp.toRealPath();
    Files.writeString(root.resolve("a b.txt"), "one");
    Files.writeString(root.resolve("same.txt"), "one");
    git(root, "init", "-q");
    git(root, "add", ".");
    git(root, "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false", "commit", "-qm", "x");
    Files.writeString(root.resolve("untracked.txt"), "one");
    try (var daemon = StubDaemon.start()) {
      Ran clean = places(daemon, root, root, "--changed");
      assertThat(clean.exit()).isZero();
      assertThat(clean.err()).contains("No tracked file has changed");
      assertThat(daemon.lastRequestTo("/context")).isNull();
      Files.writeString(root.resolve("a b.txt"), "two");
      assertThat(places(daemon, root, root, "--changed").exit()).isZero();
      assertThat(daemon.lastRequestTo("/context").body()).contains("\"paths\":[\"a b.txt\"]").doesNotContain("two");
    }
  }

  private static void git(Path root, String... args) throws Exception {
    var command = new ArrayList<>(List.of("git", "-C", root.toString()));
    command.addAll(List.of(args));
    assertThat(new ProcessBuilder(command).inheritIO().start().waitFor()).isZero();
  }
}
