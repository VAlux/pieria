package dev.alvo.pieria.evaluation.context;

import dev.alvo.pieria.evaluation.context.ContextCorpus.Scenario;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextCorpusTests {
  private static final String REMEMBER = "{\"op\":\"remember\",\"as\":\"a\",\"content\":\"Ten.\"}";
  private static final String QUERY = "{\"op\":\"query\",\"query\":\"?\",\"required\":[{\"revision\":\"a\",\"spans\":\"Ten\"}]}";
  @TempDir Path directory;

  @Test
  void coversEveryCategoryInBothPartitions() {
    ContextCorpus corpus = ContextCorpus.read(ContextCorpus.DEFAULT_PATH);

    assertThat(corpus.scenarios()).hasSizeGreaterThanOrEqualTo(40);
    var partitions = corpus.scenarios().stream().collect(Collectors.groupingBy(Scenario::category,
      Collectors.mapping(Scenario::partition, Collectors.toSet())));
    assertThat(partitions).containsOnlyKeys("code-decisions", "documents", "file-context", "schedules", "competing-sources", "sessions", "trace-remedies");
    assertThat(partitions.values()).allSatisfy(found -> assertThat(found).containsExactlyInAnyOrder("dev", "held-out"));
    assertThat(corpus.partition("dev").size() + corpus.partition("held-out").size()).isEqualTo(corpus.partition("all").size());
  }

  @Test
  void theDigestFollowsTheContentButNotTheLineEndings() throws IOException {
    String file = file("dev", null, REMEMBER, QUERY);
    String digest = read(file).digest();

    assertThat(read(file.replace("\n", "\r\n")).digest()).isEqualTo(digest);
    assertThat(read(file.replace("Ten.", "Ten!")).digest()).isNotEqualTo(digest);
  }

  @Test
  void refusesWhatWouldQuietlyWeakenACase() {
    refused(file("dev", null, REMEMBER, QUERY.replace("\"required\"", "\"requird\"")), "requird");
    refused(file("dev", null, REMEMBER.replace("remember", "rember"), QUERY), "unknown operation rember");
    refused(file("dev", null, QUERY, REMEMBER), "'a' is used before it is defined");
    refused(file("dev", null, REMEMBER, "{\"op\":\"query\",\"query\":\"?\"}"), "a query expects nothing");
    refused(file("dev", null, REMEMBER), "nothing is asked");
    refused(file("test", null, REMEMBER, QUERY), "unknown partition");
  }

  @Test
  void aFamilyStaysInOnePartition() {
    String one = scenario("one", "dev", "shared", REMEMBER, QUERY), two = scenario("two", "held-out", "shared", REMEMBER, QUERY);

    refused("{\"version\":1,\"category\":\"c\",\"scenarios\":[" + one + "," + two + "]}", "spans both partitions");
  }

  private void refused(String file, String problem) {
    assertThatThrownBy(() -> read(file)).hasStackTraceContaining(problem);
  }

  private ContextCorpus read(String file) throws IOException {
    Files.writeString(directory.resolve("corpus.json"), file);
    return ContextCorpus.read(directory);
  }

  private static String file(String partition, String family, String... steps) {
    return "{\"version\":1,\"category\":\"c\",\n\"scenarios\":[" + scenario("one", partition, family, steps) + "]}";
  }

  private static String scenario(String id, String partition, String family, String... steps) {
    return "{\"id\":\"" + id + "\",\"partition\":\"" + partition + "\"" + (family == null ? "" : ",\"family\":\"" + family + "\"")
      + ",\"steps\":[" + String.join(",", steps) + "]}";
  }
}
