package dev.alvo.pieria.ingestion.trace;

import dev.alvo.pieria.api.request.TraceStatus;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Names the kind of failure a redacted trace shows, from a small fixed vocabulary. It prefers silence: output that fits
 * no class, or two, has none. The text itself never becomes a key.
 */
final class FailureClassifier {

  static final String TEST = "test.failed";
  static final String COMPILE = "compile.failed";
  static final String DEPENDENCY = "dependency.unresolved";

  // Every repetition stays inside one line and is bounded, so the time is flat on any output.
  private static final Map<String, Pattern> SIGNALS = Map.of(
    TEST, Pattern.compile("There were failing tests|There are test failures"
      + "|(?m:^[ \\t]*[A-Za-z_][\\w.$]{0,200}(?:\\(\\))?[ \\t]+> [^\\n]{0,300} FAILED[ \\t]*$)"
      + "|Tests run: \\d+, (?:Failures: [1-9]|Failures: \\d+, Errors: [1-9])|(?m:^--- FAIL: )|test result: FAILED"
      + "|Tests:[ \\t]+\\d+ failed|(?m:^=+ [^\\n]{0,80}\\d+ failed)"),
    COMPILE, Pattern.compile("Compilation failed|COMPILATION ERROR|:compile\\w{0,60} FAILED|error: cannot find symbol"
      + "|error TS\\d+:|error\\[E\\d+]|could not compile `|error CS\\d+:"),
    DEPENDENCY, Pattern.compile("Could not resolve all |Could not resolve dependencies|Could not find artifact "
      + "|Could not find [\\w.-]{1,100}:[\\w.-]{1,100}:|npm (?:ERR!|error) code (?:E404|ERESOLVE|ETARGET)"
      + "|No matching distribution found|failed to select a version for|no required module provides package"));

  private FailureClassifier() {
  }

  /** The class of a failed call, or null when it is unknown or the output shows several. */
  static String classify(TraceEvent event) {
    if (event.status() != TraceStatus.FAILURE) return null;
    String text = (event.error() == null ? "" : event.error()) + "\n" + (event.output() == null ? "" : event.output());
    List<String> found = SIGNALS.entrySet().stream().filter(signal -> signal.getValue().matcher(text).find())
      .map(Map.Entry::getKey).toList();
    return found.size() == 1 ? found.getFirst() : null;
  }
}
