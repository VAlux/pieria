package dev.alvo.pieria.ingestion.trace;

import dev.alvo.pieria.api.request.TraceStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class FailureClassifierTests {
  private static String classify(TraceStatus status, String error, String output) {
    return FailureClassifier.classify(new TraceEvent("t", "s", "Bash", "x", output, status, 1, error, Instant.EPOCH, false, 0, null));
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
    "FooTests > works() FAILED|test.failed",
    "--- FAIL: TestX (0.00s)|test.failed",
    "Tests run: 4, Failures: 1, Errors: 0|test.failed",
    "> Task :daemon:compileJava FAILED|compile.failed",
    "src/a.ts(1,2): error TS2322: no|compile.failed",
    "Could not resolve all files for configuration ':cli:runtime'.|dependency.unresolved",
    "npm ERR! code ERESOLVE|dependency.unresolved",
    "Tests run: 4, Failures: 0, Errors: 0|",
    "BUILD FAILED|"})
  void namesOnlyWhatItRecognizes(String text, String expected) {
    assertThat(classify(TraceStatus.FAILURE, text, "")).isEqualTo(expected);
    assertThat(classify(TraceStatus.FAILURE, null, "BUILD\n" + text)).isEqualTo(expected);
  }

  @Test
  void conflictingSignalsAndSuccessHaveNoClass() {
    assertThat(classify(TraceStatus.FAILURE, "Compilation failed", "FooTests > works() FAILED")).isNull();
    assertThat(classify(TraceStatus.SUCCESS, "Compilation failed", "")).isNull();
  }

  @Test
  void staysFastOnHostileOutput() {
    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> classify(TraceStatus.FAILURE, "a".repeat(200_000) + " > ".repeat(50_000), "="));
  }
}
