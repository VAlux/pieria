package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.evaluation.LiveDaemon;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Scenario;
import dev.alvo.pieria.evaluation.context.ContextReport.Comparison;
import dev.alvo.pieria.evaluation.context.ContextReport.Latency;
import dev.alvo.pieria.evaluation.context.ContextReport.Result;
import dev.alvo.pieria.evaluation.context.ContextReport.Setup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Boots a real daemon on a throwaway store, plays the corpus against it and writes the report. */
public final class ContextEval {
  /** A request slower than this counts as a timeout in the latency run. */
  private static final Duration LATENCY_TIMEOUT = Duration.ofSeconds(5);

  private ContextEval() {
  }

  public static void main(String... args) throws IOException {
    if (List.of(args).contains("--help")) {
      System.out.println(ContextEvalConfig.USAGE);
      return;
    }
    ContextEvalConfig config;
    try {
      config = ContextEvalConfig.parse(args);
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      System.exit(2);
      return;
    }
    ContextReport report = run(config);
    print(report);

    Files.createDirectories(config.out());
    String name = "context-" + report.generatedAt().replace(':', '-');
    Path data = config.out().resolve(name + ".json"), page = config.out().resolve(name + ".html");
    new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(data.toFile(), report);
    Files.writeString(page, ContextHtml.render(report));
    System.out.println("\nreport: " + data + "\n        " + page);

    if (!report.failures().isEmpty()) System.exit(1);
    if (config.freeze()) {
      Incumbent.of(report, false).write(Incumbent.DEFAULT_PATH);
      System.out.println("frozen: " + Incumbent.DEFAULT_PATH);
    }
  }

  static ContextReport run(ContextEvalConfig config) throws IOException {
    ContextCorpus corpus = ContextCorpus.read(config.corpus());
    // What a real model learns from a trace batch can't be scored word for word, so those scenarios need the stub.
    List<Scenario> scenarios = corpus.partition(config.split()).stream()
      .filter(scenario -> config.models() == null || scenario.steps().stream().noneMatch(step -> step.op().equals("traces"))).toList();
    // Read before anything runs, so a wrong path fails at once.
    Path against = config.baseline() == null ? Incumbent.DEFAULT_PATH : config.baseline();
    Incumbent incumbent = config.freeze() ? null : Incumbent.read(against);

    ContextReport report;
    try (StubModelServer stub = new StubModelServer()) {
      try (LiveDaemon daemon = start(config, stub)) {
        ContextRunner runner = new ContextRunner(daemon.baseUrl(), stub);
        List<Result> results = runner.run(scenarios, config.budgets());
        List<Latency> latencies = new ArrayList<>();
        if (config.latency() > 0) {
          for (int budget : config.budgets()) latencies.add(warm(runner, scenarios, budget, config.latency()));
        }
        boolean stubbed = config.models() == null;
        report = new ContextReport(ContextReport.SCHEMA, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(),
          new Setup(commit(), corpus.version(), corpus.digest(), config.split(), config.budgets(), Tokens.TOKENIZER, stubbed,
            stubbed ? Map.of("embedding", StubModelServer.NAME) : daemon.modelMetadata(), daemon.settings("pieria.retrieval."), machine()),
          ContextReport.summarize(results), results, latencies, null);
      }
      if (config.cold() > 0) {
        for (int budget : config.budgets()) report.latencies().add(cold(config, stub, scenarios.getFirst(), budget));
      }
    }
    if (incumbent == null) return report;
    Comparison comparison = incumbent.compare(report, against.getFileName().toString());
    return new ContextReport(report.schema(), report.generatedAt(), report.setup(), report.summaries(), report.results(), report.latencies(), comparison);
  }

  /** Background work that calls a chat model is off: it can't help context and would only make runs differ. */
  static LiveDaemon start(ContextEvalConfig config, StubModelServer stub) {
    List<String> args = new ArrayList<>(List.of("--pieria.ingestion.vectorization-interval-ms=25", "--pieria.sleep.auto=false",
      "--pieria.importance.scheduler-enabled=false", "--logging.level.root=WARN", "--logging.level.dev.alvo.pieria=WARN",
      "--logging.level.dev.alvo.pieria.model=WARN"));
    if (config.models() == null) args.add("--pieria.model.seed-ollama-url=" + stub.baseUrl());
    return LiveDaemon.start(config.config(), config.models(), args);
  }

  private static Latency warm(ContextRunner runner, List<Scenario> scenarios, int budget, int requests) {
    List<Runnable> questions = scenarios.stream().map(scenario -> runner.prepare(scenario, budget, LATENCY_TIMEOUT)).toList();
    // One unmeasured round, so that no question pays for the first use of its profile.
    questions.forEach(ContextEval::time);
    List<Double> times = new ArrayList<>();
    for (int i = 0; i < requests; i++) times.add(time(questions.get(i % questions.size())));
    return latency("warm, " + budget + " tokens", times);
  }

  /** The first context request after a start, over one scenario's evidence. */
  private static Latency cold(ContextEvalConfig config, StubModelServer stub, Scenario scenario, int budget) {
    List<Double> times = new ArrayList<>();
    for (int i = 0; i < config.cold(); i++) {
      try (LiveDaemon daemon = start(config, stub)) {
        times.add(time(new ContextRunner(daemon.baseUrl(), stub).prepare(scenario, budget, LATENCY_TIMEOUT)));
      }
    }
    return latency("cold, " + budget + " tokens", times);
  }

  /** Null for a timeout. */
  private static Double time(Runnable request) {
    long start = System.nanoTime();
    try {
      request.run();
    } catch (UncheckedIOException e) {
      if (e.getCause() instanceof HttpTimeoutException) return null;
      throw e;
    }
    return (System.nanoTime() - start) / 1e6;
  }

  static Latency latency(String condition, List<Double> times) {
    List<Double> sorted = times.stream().filter(Objects::nonNull).sorted().toList();
    return new Latency(condition, times.size(), times.size() - sorted.size(), percentile(sorted, 50), percentile(sorted, 95));
  }

  private static Double percentile(List<Double> sorted, int percent) {
    return sorted.isEmpty() ? null : sorted.get(Math.ceilDiv(sorted.size() * percent, 100) - 1);
  }

  private static String commit() {
    String hash = git("rev-parse", "--short=12", "HEAD");
    return hash.isEmpty() ? "unknown" : hash + (git("status", "--porcelain").isEmpty() ? "" : " with local changes");
  }

  private static String git(String... arguments) {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(arguments));
    try {
      Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      return process.waitFor() == 0 ? output : "";
    } catch (IOException e) {
      return "";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "";
    }
  }

  private static String machine() {
    return System.getProperty("os.name") + " " + System.getProperty("os.version") + " " + System.getProperty("os.arch") + ", "
      + Runtime.getRuntime().availableProcessors() + " cores, Java " + Runtime.version();
  }

  private static void print(ContextReport report) {
    if (!report.setup().deterministic()) System.out.println("EXPERIMENT with real providers: not comparable with the stub.");
    for (var summary : report.summaries()) {
      if (summary.category() != null) continue;
      System.out.printf("%n%s at %d tokens, %d cases%n", summary.partition(), summary.budget(), summary.cases());
      System.out.println("  fact recall         " + summary.factRecall() + "   whole-memory prefix " + summary.baselineFactRecall());
      System.out.println("  qualified recall    " + summary.qualifiedRecall() + "   whole-memory prefix " + summary.baselineQualifiedRecall());
      System.out.println("  conflict coverage   " + summary.conflictCoverage());
      System.out.println("  freshness coverage  " + summary.freshnessCoverage());
      System.out.println("  repeat cost         " + summary.repeatCost() + "   without session delivery " + summary.completeRepeatCost());
      System.out.println("  session coverage    " + summary.sessionCoverage());
      System.out.println("  no-match and errors " + summary.outcomes());
      System.out.println("  exposure errors     " + summary.exposureErrors());
      System.out.println("  tokens              " + summary.tokens() + "   unbounded recall " + summary.recallTokens());
    }
    report.latencies().forEach(latency -> System.out.printf("%n%s: p50 %.1f ms, p95 %.1f ms, %d of %d timed out%n",
      latency.condition(), latency.p50Millis(), latency.p95Millis(), latency.timeouts(), latency.requests()));
    if (report.comparison() != null) System.out.println("\nagainst " + report.comparison().against() + ": " + report.comparison().verdict());
    if (!report.failures().isEmpty()) System.out.println("\nFAILURES\n  " + String.join("\n  ", report.failures()));
  }
}
