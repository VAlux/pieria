package dev.alvo.pieria.evaluation.context;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/** The flags of {@code contextEval}. An unknown or malformed one fails at once rather than measuring something else. */
record ContextEvalConfig(String split, List<Integer> budgets, Path corpus, Path baseline, Path config, Path models, Path out,
                         int latency, int cold, boolean freeze) {
  static final String USAGE = """
    usage: contextEval [options]

      --split=<dev|held-out|all>  scenarios to run (default: dev). Run held-out only once parameters are frozen
      --budgets=<n,n>             token budgets, 1 to 16384 (default: 1500,4000)
      --baseline=<path>           frozen result or earlier report to compare with (default: the checked-in incumbent)
      --config=<path>             daemon config file layered over the bundled defaults
      --models=<path>             measure with real providers instead of the stub; labelled as an experiment
      --latency=<n>               also time n warm requests per budget (use at least 100)
      --cold=<n>                  also time the first request after each of n daemon starts per budget
      --corpus=<dir>              corpus directory
      --out=<dir>                 report directory (default: pieria-eval-reports)
      --freeze                    replace the incumbent with this run; needs --split=all and no failures
      --help                      print this and exit
    """;

  static ContextEvalConfig parse(String... args) {
    String split = ContextCorpus.DEV;
    List<Integer> budgets = List.of(1500, 4000);
    Path corpus = ContextCorpus.DEFAULT_PATH, baseline = null, config = null, models = null, out = Path.of("pieria-eval-reports");
    int latency = 0, cold = 0;
    boolean freeze = false;
    for (String arg : args) {
      if (arg.equals("--freeze")) {
        freeze = true;
        continue;
      }
      String[] pair = arg.split("=", 2);
      if (pair.length != 2 || pair[1].isBlank()) throw new IllegalArgumentException("unknown or empty argument: " + arg + "\n\n" + USAGE);
      String value = pair[1].strip();
      switch (pair[0]) {
        case "--split" -> {
          if (!List.of(ContextCorpus.DEV, ContextCorpus.HELD_OUT, "all").contains(value)) throw new IllegalArgumentException("unknown split: " + value + "\n\n" + USAGE);
          split = value;
        }
        case "--budgets" -> budgets = Arrays.stream(value.split(",")).map(n -> number(arg, n, ContextRunner.MAX_BUDGET)).distinct().sorted().toList();
        case "--corpus" -> corpus = Path.of(value);
        case "--baseline" -> baseline = Path.of(value);
        case "--config" -> config = Path.of(value);
        case "--models" -> models = Path.of(value);
        case "--out" -> out = Path.of(value);
        case "--latency" -> latency = number(arg, value, Integer.MAX_VALUE);
        case "--cold" -> cold = number(arg, value, Integer.MAX_VALUE);
        default -> throw new IllegalArgumentException("unknown flag: " + arg + "\n\n" + USAGE);
      }
    }
    if (freeze && (!split.equals("all") || models != null)) {
      throw new IllegalArgumentException("--freeze needs --split=all and the stub provider\n\n" + USAGE);
    }
    return new ContextEvalConfig(split, budgets, corpus, baseline, config, models, out, latency, cold, freeze);
  }

  private static int number(String arg, String value, int max) {
    try {
      int number = Integer.parseInt(value.strip());
      if (number >= 1 && number <= max) return number;
    } catch (NumberFormatException e) {
      // Reported below with the flag it came from.
    }
    throw new IllegalArgumentException("not a positive number in range: " + arg + "\n\n" + USAGE);
  }
}
