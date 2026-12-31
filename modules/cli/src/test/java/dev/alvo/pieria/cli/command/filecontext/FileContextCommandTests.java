package dev.alvo.pieria.cli.command.filecontext;

import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.cli.PieriaCli;
import dev.alvo.pieria.cli.modules.filecontext.ClaudeCodeFileHook;
import dev.alvo.pieria.cli.modules.filecontext.FileBindings;
import dev.alvo.pieria.cli.testsupport.StubDaemon;
import dev.alvo.pieria.cli.testsupport.TempUserHome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The opt-in and the hook it installs, as a user and Claude Code run them, against a loopback daemon. */
class FileContextCommandTests {
  private static final String ID = "0123456789abcdef0123456789abcdef";
  private static final String ANSWER = """
    {"text":"[own · h1] Keep the speaking date","tokens":9,"tokenBudget":570,"tokenizer":"o200k_base",
     "pieces":[{"handle":"h1","owner":"work","reason":"linked_file","tokens":9}],"omissions":[],"deliveryId":"d1"}
    """;

  private final ObjectMapper json = new ObjectMapper();
  @TempDir Path temp;
  private Path repo;
  private TempUserHome home;
  private StubDaemon daemon;

  private record Run(int exit, String out, String err) {
  }

  @BeforeEach void setUp() throws IOException {
    home = TempUserHome.at(Files.createDirectory(temp.resolve("home")));
    repo = Files.createDirectory(temp.resolve("repo")).toRealPath();
    Files.createDirectory(repo.resolve(".git"));
    Files.createDirectory(repo.resolve("my src"));
    Files.writeString(repo.resolve("my src/A.java"), "class A {}");
    daemon = StubDaemon.start().stub("/context", 200, ANSWER).stub("/code/repositories", 200, repositories(repo));
  }

  @AfterEach void tearDown() {
    daemon.close();
    home.close();
  }

  private String repositories(Path root) {
    return json.writeValueAsString(Map.of("repositories", List.of(Map.of("repositoryId", ID, "root", root.toString()))));
  }

  private Run run(String stdin, String... args) {
    InputStream in = System.in;
    PrintStream out = System.out, err = System.err;
    var printed = new ByteArrayOutputStream();
    var failed = new ByteArrayOutputStream();
    try {
      System.setIn(new ByteArrayInputStream(stdin.getBytes(StandardCharsets.UTF_8)));
      System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
      System.setErr(new PrintStream(failed, true, StandardCharsets.UTF_8));
      int exit = new CommandLine(new PieriaCli()).execute(args);
      return new Run(exit, printed.toString(StandardCharsets.UTF_8), failed.toString(StandardCharsets.UTF_8));
    } finally {
      System.setIn(in);
      System.setOut(out);
      System.setErr(err);
    }
  }

  private Run enable(String... extra) {
    return enableAt(daemon.baseUrl(), extra);
  }

  private Run enableAt(String url, String... extra) {
    var args = new ArrayList<>(List.of("file-context", "enable", "--profile", "work", "--project-dir", repo.toString(),
      "--daemon-url", url));
    // A test machine may be busy. How long the hook waits is tested on its own.
    if (!List.of(extra).contains("--timeout-ms")) args.addAll(List.of("--timeout-ms", "5000"));
    args.addAll(List.of(extra));
    return run("", args.toArray(String[]::new));
  }

  private Run event(Map<String, Object> fields) {
    return run(json.writeValueAsString(fields), "hook", "claude-code", "file-context");
  }

  private Run touch(Path file, String... more) {
    var fields = new java.util.HashMap<String, Object>(Map.of("session_id", "s1", "hook_event_name", "PostToolUse", "cwd", repo.toString(),
      "tool_name", "Edit", "tool_input", Map.of("file_path", file.toString(), "old_string", "secret body")));
    for (int i = 0; i < more.length; i += 2) fields.put(more[i], more[i + 1]);
    return event(fields);
  }

  private void assertSilent(Run run) {
    assertThat(run).isEqualTo(new Run(0, "", ""));
  }

  private List<String> calls() {
    return daemon.requests().stream().filter(r -> r.path().contains("/context")).map(r -> r.method() + " " + r.path()).toList();
  }

  @Test void tellsClaudeWhatIsTiedToTheFileAndConfirmsAfterwards() {
    assertThat(enable().exit()).isZero();
    Run run = touch(repo.resolve("my src/A.java"), "agent_id", "a7");
    assertThat(run.exit()).isZero();
    assertThat(run.err()).isEmpty();
    JsonNode output = json.readTree(run.out()).path("hookSpecificOutput");
    assertThat(output.path("hookEventName").asString()).isEqualTo("PostToolUse");
    assertThat(output.path("additionalContext").asString()).startsWith("[pieria]").endsWith("Keep the speaking date");
    assertThat(run.out()).doesNotContain("decision", "continue");
    assertThat(daemon.lastRequestTo("/context").body())
      .contains("\"paths\":[\"my src/A.java\"]", "\"mode\":\"file\"", "\"repositoryId\":\"" + ID + "\"", "\"subagent\":\"a7\"",
        "\"delivery\":\"unseen\"", "\"sessionId\":\"s1\"")
      .doesNotContain("secret body", repo.toString(), "query");
    assertThat(calls()).containsExactly("POST /v1/profiles/work/context", "POST /v1/profiles/work/context/deliveries/d1/ack");
  }

  @Test void isSilentWithoutAnOptInEvenWhenTheCheckoutBringsTheHook() throws IOException {
    new ClaudeCodeFileHook().install(repo, "pieria", new dev.alvo.pieria.cli.log.Logger());
    Files.writeString(repo.resolve("file-context.json"), "{\"bindings\":[]}");
    assertSilent(touch(repo.resolve("my src/A.java")));
    assertThat(calls()).isEmpty();
  }

  @Test void isSilentForAnythingOutsideTheCheckout() throws IOException {
    enable();
    Path elsewhere = Files.writeString(temp.resolve("B.java"), "class B {}");
    Files.createSymbolicLink(repo.resolve("link.java"), elsewhere);
    assertSilent(touch(elsewhere));
    assertSilent(touch(repo.resolve("link.java")));
    assertSilent(touch(repo.resolve("../B.java")));
    assertSilent(touch(Path.of("my src/A.java")));
    assertSilent(touch(repo.resolve("my src/A.java"), "cwd", temp.toString()));
    assertThat(calls()).isEmpty();
  }

  @Test void isSilentForEventsItDoesNotKnow() {
    enable();
    String file = repo.resolve("my src/A.java").toString();
    assertSilent(run("not json", "hook", "claude-code", "file-context"));
    assertSilent(event(Map.of("hook_event_name", "PostToolUse", "cwd", repo.toString(), "tool_input", Map.of("file_path", file))));
    assertSilent(event(Map.of("session_id", "s1", "hook_event_name", "PreToolUse", "cwd", repo.toString(), "tool_input", Map.of("file_path", file))));
    assertSilent(event(Map.of("session_id", "s1", "hook_event_name", "PostToolUse", "cwd", repo.toString(),
      "tool_input", Map.of("command", "cat " + file))));
    assertThat(calls()).isEmpty();
  }

  @Test void aWindowIsRenewedWhenItMayHaveLostText() {
    enable();
    Path file = repo.resolve("my src/A.java");
    touch(file);
    String first = generation();
    touch(file);
    assertThat(generation()).isEqualTo(first);
    for (String event : List.of("PreCompact", "SessionStart")) {
      String before = generation();
      assertSilent(event(Map.of("session_id", "s1", "hook_event_name", event)));
      touch(file);
      assertThat(generation()).isNotEqualTo(before);
    }
    String other = generation();
    event(Map.of("session_id", "s2", "hook_event_name", "PreCompact"));
    touch(file);
    assertThat(generation()).as("another session's compaction").isEqualTo(other);
  }

  private String generation() {
    return json.readTree(daemon.lastRequestTo("/context").body()).path("generation").asString();
  }

  @Test void nothingNewSaysNothing() {
    enable();
    daemon.stub("/context", 200, "{\"text\":\"\",\"tokens\":0,\"pieces\":[],\"omissions\":[],\"deliveryStatus\":\"all_seen\"}");
    assertSilent(touch(repo.resolve("my src/A.java")));
    daemon.stub("/context", 200, "{\"text\":\"1 more\",\"tokens\":2,\"pieces\":[],\"omissions\":[]}");
    assertSilent(touch(repo.resolve("my src/A.java")));
    daemon.stub("/context", 500, "{}");
    assertSilent(touch(repo.resolve("my src/A.java")));
    daemon.stub("/context", 200, "not json");
    assertSilent(touch(repo.resolve("my src/A.java")));
  }

  @Test void tooMuchTextIsGivenBackInsteadOfCut() {
    enable();
    daemon.stub("/context", 200, ANSWER.replace("Keep", "Keep" + "é".repeat(3000)));
    assertSilent(touch(repo.resolve("my src/A.java")));
    assertThat(calls()).endsWith("DELETE /v1/profiles/work/context/deliveries/d1");
  }

  @Test void anUnavailableDaemonIsSilent() {
    enable();
    daemon.close();
    assertSilent(touch(repo.resolve("my src/A.java")));
  }

  @Test void aSlowDaemonIsNotWaitedFor() throws IOException {
    // Headers at once and a body that never ends, which an HTTP timeout alone would wait for.
    HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    slow.setExecutor(task -> Thread.ofVirtual().start(task));
    slow.createContext("/", exchange -> {
      byte[] body = repositories(repo).getBytes(StandardCharsets.UTF_8);
      if (exchange.getRequestURI().getPath().endsWith("/code/repositories")) {
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      } else {
        exchange.sendResponseHeaders(200, 0);
        exchange.getResponseBody().flush();
        // Never closed.
      }
    });
    slow.start();
    try {
      assertThat(enableAt("http://127.0.0.1:" + slow.getAddress().getPort(), "--timeout-ms", "300").exit()).isZero();
      long before = System.nanoTime();
      assertSilent(touch(repo.resolve("my src/A.java")));
      assertThat(System.nanoTime() - before).isLessThan(5_000_000_000L);
    } finally {
      slow.stop(0);
    }
  }

  @Test void enablingKeepsOtherSettingsAndDisablingRemovesOnlyItsOwn() throws IOException {
    Path settings = ClaudeCodeFileHook.settings(repo);
    Files.createDirectories(settings.getParent());
    String mine = "{\"model\":\"x\",\"hooks\":{\"PostToolUse\":[{\"matcher\":\"Edit\",\"hooks\":[{\"type\":\"command\",\"command\":\"lint\"}]}]}}";
    Files.writeString(settings, mine);
    enable();
    enable();
    JsonNode wired = json.readTree(Files.readString(settings));
    assertThat(wired.path("hooks").path("PostToolUse").size()).isEqualTo(2);
    assertThat(wired.path("hooks").path("PostToolUse").get(1).path("matcher").asString()).contains("Read", "Edit", "Write");
    assertThat(wired.path("hooks").propertyNames()).contains("SessionStart", "PreCompact");
    assertThat(FileBindings.ofUser().all()).hasSize(1);
    assertThat(run("", "file-context", "status").out()).contains(repo.toString(), "profile work");

    assertThat(run("", "harness", "uninstall", "claude-code", "--project-dir", repo.toString()).exit()).isZero();
    assertThat(json.readTree(Files.readString(settings))).isEqualTo(json.readTree(mine));
    assertThat(FileBindings.ofUser().all()).isEmpty();
    assertThat(run("", "file-context", "disable", "--project-dir", repo.toString()).out()).contains("not on");
  }

  @Test void aCheckoutTheDaemonNeverScannedIsNotGuessed() {
    daemon.stub("/code/repositories", 200, repositories(Path.of("/workspace/repo")));
    Run refused = enable();
    assertThat(refused.exit()).isEqualTo(1);
    assertThat(refused.err()).contains("has not scanned", ID, "/workspace/repo");
    assertThat(ClaudeCodeFileHook.settings(repo)).doesNotExist();
    assertThat(enable("--repository", ID).exit()).as("Docker sees another path").isZero();
    assertThat(enable("--repository", "f".repeat(32)).exit()).isEqualTo(1);
    assertThat(enable("--harness", "codex").exit()).isEqualTo(2);
    assertThat(touch(repo.resolve("my src/A.java")).out()).contains("speaking date");
  }
}
