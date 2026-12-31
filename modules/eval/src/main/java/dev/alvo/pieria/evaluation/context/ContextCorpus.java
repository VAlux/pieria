package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.tools.Hash;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The versioned synthetic corpus: one JSON file per category, read in name order. A typo must not quietly weaken a case,
 * so unknown fields, unknown operations and names used before they are defined all fail the read.
 *
 * @param digest covers every file's bytes, so a result can only be compared with one from the same corpus
 */
public record ContextCorpus(int version, String digest, List<Scenario> scenarios) {

  static final Path DEFAULT_PATH = Path.of("modules/eval/src/test/resources/context/corpus");
  static final String DEV = "dev";
  static final String HELD_OUT = "held-out";
  private static final Set<String> SEEDS = Set.of("space", "remember", "events", "revise", "forget", "conflict", "explain",
    "reopen", "code", "link", "folder", "mark", "traces");

  record CorpusFile(int version, String category, List<Scenario> scenarios) {}

  /**
   * @param family    scenarios that share documents, sessions or paraphrases; one family never spans both partitions
   * @param budgets   when set, the only budgets the scenario runs at
   */
  public record Scenario(String id, String category, String partition, String family, String about, List<Integer> budgets,
                         List<Step> steps) {
    Scenario in(String fileCategory) {
      return new Scenario(id, fileCategory, partition, family == null ? id : family, about, budgets, steps);
    }
  }

  /** A fact the answer must contain: any of {@code spans}, word for word, in the text of {@code revision}. */
  public record Required(String revision, @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY) List<String> spans,
                         String citation) {
    String key() {
      return revision + ": " + spans.getFirst();
    }
  }

  /**
   * A qualification a claim must carry. A {@code conflict} applies to both {@code sides} and quotes {@code says}; a
   * {@code freshness} notice applies to {@code claim}, and names {@code target} and what happened to it ({@code says}).
   */
  public record Notice(String kind, List<String> sides, String claim, String target, String says) {
    boolean conflict() {
      return "conflict".equals(kind);
    }

    boolean appliesTo(String revision) {
      return conflict() ? sides.contains(revision) : revision.equals(claim);
    }
  }

  /** One context window of one session. {@code ack} false means the text never arrived. */
  public record Session(String id, String generation, Boolean ack) {
    boolean acknowledged() {
      return ack == null || ack;
    }
  }

  /** One tool call. It ran a minute after the one before it, unless {@code minute} says when. */
  public record Trace(String command, String status, String error, String role, Integer minute) {}

  /** What the asker works on, in the words of the request. */
  public record Work(String commandSignature, String module, List<String> stack, String failure, String role) {}

  /**
   * One operation, in order. Seed operations use the first group of fields, {@code query} and {@code expand} the second.
   *
   * @param as                 the name the created space, revision, conflict or instant gets
   * @param content            one string, or lines
   * @param count              for {@code events}: how many to store, with <code>{n}</code> replaced by the number
   *                           and a word more in each than in the one before
   * @param asOf               a timestamp; {@code knownAsOf} may also be {@code @name} of a {@code mark}
   * @param forbidden          text that must not appear anywhere, in metadata or behind a handle
   * @param forbiddenRevisions revisions that must not be delivered at this instant
   * @param expect             {@code no_match}, {@code all_seen} or null for evidence
   * @param status             the expected HTTP status when it is not 200
   * @param traces             for {@code traces}: the batch, from which the stub model learns {@code content} about
   *                           {@code command}, citing the calls numbered {@code evidence}
   * @param remedies           the remedies that must be offered for {@code work}. Any other one fails the run
   * @param paths              the files or folders asked about, with or without a query. {@code folder} ties {@code memory} to {@code path}
   * @param boundary           also ask at exactly the size of the complete answer, and at one token less
   */
  public record Step(String op, String as, String space, String parent, String type,
                     @JsonFormat(with = JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY) List<String> content,
                     String key, String source, String document, String validFrom, String validTo, String invalidateAt,
                     String memory, List<String> sides, String conflict, String reason, String path, String target,
                     Integer count,
                     String query, String asOf, String knownAsOf, List<String> includeSources, List<String> excludeSources,
                     Session session, List<Required> required, List<Notice> notices, List<String> forbidden,
                     List<String> forbiddenRevisions, String expect, Integer status, Integer budget, boolean boundary,
                     String command, List<Trace> traces, List<Integer> evidence, Work work, List<String> remedies,
                     List<String> paths) {
    public Step {
      required = required == null ? List.of() : required;
      notices = notices == null ? List.of() : notices;
      forbidden = forbidden == null ? List.of() : forbidden;
      forbiddenRevisions = forbiddenRevisions == null ? List.of() : forbiddenRevisions;
      remedies = remedies == null ? List.of() : remedies;
      space = space == null ? "main" : space;
      status = status == null ? 200 : status;
    }

    String text() {
      return content == null ? null : String.join("\n", content);
    }

    /** What was asked, for a reader of the report. */
    String asked() {
      return paths == null ? query : (query == null ? "" : query + " ") + paths;
    }

    boolean asks() {
      return op.equals("query") || op.equals("expand");
    }
  }

  public static ContextCorpus read(Path directory) {
    ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    try (var listing = Files.list(directory)) {
      List<Path> files = listing.filter(file -> file.toString().endsWith(".json")).sorted().toList();
      if (files.isEmpty()) throw new IllegalArgumentException("no corpus files in " + directory.toAbsolutePath());
      Set<Integer> versions = new HashSet<>();
      List<Scenario> scenarios = new ArrayList<>();
      StringBuilder bytes = new StringBuilder();
      for (Path file : files) {
        // A Windows checkout may rewrite line endings, which changes nothing here.
        String text = Files.readString(file).replace("\r\n", "\n");
        bytes.append(file.getFileName()).append('\0').append(text).append('\0');
        CorpusFile read = json.readValue(text, CorpusFile.class);
        versions.add(read.version);
        read.scenarios.forEach(scenario -> scenarios.add(scenario.in(read.category)));
      }
      if (versions.size() != 1) throw new IllegalArgumentException("corpus files disagree on the version: " + versions);
      validate(scenarios);
      return new ContextCorpus(versions.iterator().next(), Hash.sha256Hex(bytes.toString().getBytes(StandardCharsets.UTF_8)), List.copyOf(scenarios));
    } catch (IOException e) {
      throw new UncheckedIOException("could not read the context corpus in " + directory, e);
    }
  }

  /** The scenarios of {@code split}: {@code dev}, {@code held-out} or {@code all}. */
  List<Scenario> partition(String split) {
    return scenarios.stream().filter(scenario -> split.equals("all") || scenario.partition.equals(split)).toList();
  }

  static void validate(List<Scenario> scenarios) {
    Set<String> ids = new HashSet<>();
    Map<String, String> families = new HashMap<>();
    for (Scenario scenario : scenarios) {
      check(scenario, ids.add(scenario.id), "duplicate id");
      check(scenario, DEV.equals(scenario.partition) || HELD_OUT.equals(scenario.partition), "unknown partition " + scenario.partition);
      String other = families.putIfAbsent(scenario.family, scenario.partition);
      check(scenario, other == null || other.equals(scenario.partition), "family " + scenario.family + " spans both partitions");
      Set<String> names = new HashSet<>();
      boolean asked = false;
      for (Step step : scenario.steps) {
        check(scenario, step.asks() || SEEDS.contains(step.op), "unknown operation " + step.op);
        List<String> used = new ArrayList<>(step.forbiddenRevisions);
        used.addAll(step.remedies);
        step.required.forEach(fact -> {
          used.add(fact.revision);
          check(scenario, fact.spans != null && fact.spans.stream().noneMatch(String::isBlank) && !fact.spans.isEmpty(), "a required fact has no span");
        });
        step.notices.forEach(notice -> {
          check(scenario, notice.says != null && (notice.conflict() ? notice.sides != null && notice.sides.size() == 2
            : "freshness".equals(notice.kind) && notice.claim != null && notice.target != null), "incomplete notice");
          used.addAll(notice.conflict() ? notice.sides : List.of(notice.claim));
        });
        if (step.memory != null) used.add(step.memory);
        if (step.sides != null) used.addAll(step.sides);
        if (step.conflict != null) used.add(step.conflict);
        if (step.knownAsOf != null && step.knownAsOf.startsWith("@")) used.add(step.knownAsOf.substring(1));
        used.forEach(name -> check(scenario, names.contains(name), "'" + name + "' is used before it is defined"));
        check(scenario, step.expect == null || step.required.isEmpty(), "an empty answer cannot require facts");
        // An answer nobody could get wrong measures nothing.
        check(scenario, !step.asks() || step.status != 200 || step.expect != null || !step.required.isEmpty(), "a query expects nothing");
        if (step.as != null) check(scenario, names.add(step.as), "'" + step.as + "' is defined twice");
        asked |= step.asks();
      }
      check(scenario, asked, "nothing is asked");
    }
  }

  private static void check(Scenario scenario, boolean holds, String problem) {
    if (!holds) throw new IllegalArgumentException("scenario " + scenario.id + ": " + problem);
  }
}
