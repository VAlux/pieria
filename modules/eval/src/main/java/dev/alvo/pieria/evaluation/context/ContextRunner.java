package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Required;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Scenario;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Session;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Step;
import dev.alvo.pieria.evaluation.context.ContextReport.Kind;
import dev.alvo.pieria.evaluation.context.ContextReport.Packing;
import dev.alvo.pieria.evaluation.context.ContextReport.Repeat;
import dev.alvo.pieria.evaluation.context.ContextReport.Result;
import dev.alvo.pieria.evaluation.context.ContextScorer.Answer;
import dev.alvo.pieria.evaluation.context.ContextScorer.Fact;
import dev.alvo.pieria.evaluation.context.ContextScorer.Score;
import dev.alvo.pieria.evaluation.context.ContextScorer.Seed;
import dev.alvo.pieria.evaluation.context.RenderedContext.Claim;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Plays scenarios against a running daemon through its public routes only. Every play gets profiles of
 * its own, and a scenario whose later steps change what is stored is played once per budget.
 */
final class ContextRunner {
  static final int MAX_BUDGET = 16384;
  private static final Duration TIMEOUT = Duration.ofSeconds(60);
  private static final String[] PADDING = "Noted briefly afterwards and filed without further comment beside earlier entries".split(" ");
  private static final Pattern MEMORY_ID = Pattern.compile("\\b[0-9a-f]{32}\\b");
  private static final Pattern CONFLICT = Pattern.compile("^! Unresolved conflict (?:with|between) .*");

  private final String baseUrl;
  private final StubModelServer model;
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  private int plays;

  ContextRunner(String baseUrl, StubModelServer model) {
    this.baseUrl = baseUrl;
    this.model = model;
  }

  private record Reply(int status, String body, JsonNode json, double millis) {}

  /** One scenario at a time: the daemon has a single writer, and concurrent seeding only makes its writes collide. */
  List<Result> run(List<Scenario> scenarios, List<Integer> budgets) {
    return scenarios.stream().flatMap(scenario -> run(scenario, budgets).stream()).toList();
  }

  private List<Result> run(Scenario scenario, List<Integer> defaults) {
    List<Integer> budgets = scenario.budgets() == null ? defaults : scenario.budgets();
    try {
      if (!repeatable(scenario)) {
        return budgets.stream().flatMap(budget -> {
          try (Play play = new Play(scenario, budget)) {
            return play.run(scenario.steps()).stream();
          }
        }).toList();
      }
      // Asking changes nothing here, so the same evidence serves every budget.
      List<Step> seeding = scenario.steps().stream().filter(step -> !step.asks()).toList();
      List<Result> results = new ArrayList<>();
      try (Play play = new Play(scenario, budgets.getFirst())) {
        play.run(seeding);
        for (int budget : budgets) {
          play.budget = budget;
          results.addAll(play.run(scenario.steps().stream().filter(Step::asks).toList()));
        }
      }
      return results;
    } catch (RuntimeException e) {
      throw new IllegalStateException("scenario " + scenario.id() + ": " + e.getMessage(), e);
    }
  }

  private static boolean repeatable(Scenario scenario) {
    boolean asked = false;
    for (Step step : scenario.steps()) {
      if (step.session() != null || asked && !step.asks()) return false;
      asked |= step.asks();
    }
    return true;
  }

  /** The first question of {@code scenario}, ready to be asked again and again; for timing. */
  Runnable prepare(Scenario scenario, int budget, Duration timeout) {
    Play play = new Play(scenario, budget);
    for (Step step : scenario.steps()) {
      if (step.op().equals("query")) {
        play.settle();
        String path = play.path(step.space()) + "/context";
        Map<String, Object> body = play.request(step, budget, false);
        return () -> send("POST", path, body, timeout);
      }
      play.seed(step);
    }
    throw new IllegalArgumentException("scenario " + scenario.id() + " asks no question");
  }

  private final class Play implements AutoCloseable {
    private final Scenario scenario;
    private int budget;
    private final int number = ++plays;
    private final List<Seed> seeds = new ArrayList<>();
    /** By alias: the profile, memory, assertion and revision a stored text got. */
    private final Map<String, Stored> stored = new HashMap<>();
    private final Map<String, JsonNode> conflicts = new HashMap<>();
    private final Map<String, String> marks = new HashMap<>();
    private final Set<String> spaces = new LinkedHashSet<>();
    private final Map<String, Window> windows = new HashMap<>();
    private final Map<String, String> openHandles = new LinkedHashMap<>();
    private boolean dirty;
    private int batches;

    private record Stored(String space, String memoryId, String assertionId, String revisionId) {}

    /** What one context window has confirmed, and how often it asked. */
    private static final class Window {
      private int turns;
      private final Set<String> claims = new HashSet<>();
      private final List<RenderedContext> received = new ArrayList<>();
    }

    private Play(Scenario scenario, int budget) {
      this.scenario = scenario;
      this.budget = budget;
    }

    private List<Result> run(List<Step> steps) {
      List<Result> results = new ArrayList<>();
      for (Step step : steps) {
        int i = scenario.steps().indexOf(step);
        switch (step.op()) {
          case "query" -> {
            settle();
            results.addAll(query(i, step));
          }
          case "expand" -> results.add(expand(i, step));
          default -> seed(step);
        }
      }
      return results;
    }

    /**
     * Word statistics span the whole database, so what an earlier play stored would shift the ranking of a later one, and
     * a run of one partition would differ from a run of both.
     */
    @Override
    public void close() {
      for (String space : spaces) must("DELETE", path(space), null);
    }

    /** Names carry the play's number, at a fixed width so that an owner label always costs the same. */
    private String profile(String space) {
      return "%s-%05d".formatted(space, number);
    }

    private String path(String space) {
      return "/v1/profiles/" + profile(space);
    }

    // ---- seeding -------------------------------------------------------------------------------------------------

    private void seed(Step step) {
      dirty = true;
      switch (step.op()) {
        case "space" -> {
          spaces.add(step.space());
          must("PUT", path(step.space()), step.parent() == null ? Map.of() : Map.of("parent", profile(step.parent())));
        }
        case "remember" -> remember(step, step.as(), step.text());
        case "events" -> {
          for (int n = 1; n <= step.count(); n++) {
            remember(step, step.space() + " event " + (seeds.size() + 1), event(step.text(), n));
          }
        }
        case "revise" -> {
          Stored old = stored.get(step.memory());
          JsonNode revised = must("POST", path(old.space) + "/memories/" + old.memoryId + "/revisions", fields("assertionId", old.assertionId,
            "expectedRevisionId", old.revisionId, "content", step.text(), "validFrom", step.validFrom(), "validTo", step.validTo(),
            "invalidateAt", step.invalidateAt()));
          if (step.as() != null) keep(step.as(), old.space, revised.path("content").asText(), revised.path("memoryId").asText(), revised);
        }
        case "forget" -> {
          Stored gone = stored.get(step.memory());
          must("DELETE", path(gone.space) + "/memories/" + gone.memoryId, null);
        }
        case "conflict" -> {
          Stored left = stored.get(step.sides().get(0)), right = stored.get(step.sides().get(1));
          conflicts.put(step.as(), must("POST", path(left.space) + "/conflicts",
            Map.of("leftRevisionId", left.revisionId, "rightRevisionId", right.revisionId, "reason", step.reason())));
        }
        case "explain", "reopen" -> {
          JsonNode conflict = conflicts.get(step.conflict());
          conflicts.put(step.conflict(), must("POST", path(step.space()) + "/conflicts/" + conflict.path("id").asText() + "/" + step.op(),
            Map.of("expectedVersionId", conflict.path("version").path("id").asText(),
              step.op().equals("explain") ? "explanation" : "reason", step.reason())));
        }
        case "code" -> {
          must("POST", path(step.space()) + "/code", fields("treeHash", "tree-" + seeds.size(), "reindex", false,
            "files", List.of(Map.of("repoRelPath", step.path(), "content", step.text()))));
          // Indexing writes memories of its own, which may be found like any other.
          for (JsonNode memory : must("GET", path(step.space()) + "/memories", null).path("memories")) {
            String content = memory.path("content").asText();
            if (seeds.stream().noneMatch(seed -> seed.owner().equals(profile(step.space())) && seed.content().equals(content))) {
              seeds.add(new Seed("derived from " + step.path(), profile(step.space()), content));
            }
          }
        }
        case "link" -> {
          Stored claim = stored.get(step.memory());
          JsonNode target = null;
          for (JsonNode found : must("GET", path(claim.space) + "/dependencies/targets?q=" + encode(step.target()), null).path("targets")) {
            if (found.path("label").asText().equals(step.target())) target = found;
          }
          if (target == null) throw new IllegalStateException("nothing to link to for " + step.target());
          must("POST", path(claim.space) + "/memories/" + claim.memoryId + "/dependencies",
            Map.of("revisionId", claim.revisionId, "target", target.path("ref").asText()));
        }
        case "folder" -> {
          Stored claim = stored.get(step.memory());
          must("POST", path(claim.space) + "/memories/" + claim.memoryId + "/folders", Map.of("revisionId", claim.revisionId, "path", step.path()));
        }
        case "traces" -> traces(step);
        case "mark" -> {
          // Recorded times are the daemon's, so the instant must fall strictly between two writes.
          pause(5);
          marks.put(step.as(), Instant.now().toString());
          pause(5);
        }
        default -> throw new IllegalArgumentException("unknown operation " + step.op());
      }
    }

    private void traces(Step step) {
      spaces.add(step.space());
      List<Map<String, Object>> batch = new ArrayList<>();
      int minute = batches++ * 60;
      for (var trace : step.traces()) {
        minute = trace.minute() == null ? minute + 1 : trace.minute();
        batch.add(fields("tool", "Bash", "args", trace.command(), "status", trace.status(), "error", trace.error(), "role", trace.role(),
          "endedAt", Instant.parse("2026-01-10T08:00:00Z").plusSeconds(60L * minute).toString()));
      }
      try {
        model.recipes(json.writeValueAsString(List.of(fields("command", step.command(), "statement", step.text(), "evidence", step.evidence()))));
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
      must("POST", path(step.space()) + "/ingest", Map.of("sessionId", "corpus-" + batches, "traces", batch));
      boolean learned = false;
      for (JsonNode memory : must("GET", path(step.space()) + "/memories?includeSuperseded=true", null).path("memories")) {
        String content = memory.path("content").asText(), id = memory.path("id").asText();
        if (seeds.stream().anyMatch(seed -> seed.owner().equals(profile(step.space())) && seed.content().equals(content))) continue;
        if (content.equals(step.text())) {
          keep(step.as(), step.space(), content, id, must("GET", path(step.space()) + "/memories/" + id + "/revisions", null).get(0));
          learned = true;
        } else {
          seeds.add(new Seed("outcome in " + step.as(), profile(step.space()), content));
        }
      }
      if (!learned) throw new IllegalStateException("nothing was learned as " + step.as());
    }

    private void remember(Step step, String alias, String content) {
      spaces.add(step.space());
      JsonNode memory = must("POST", path(step.space()) + "/memories", fields("type", step.type() != null ? step.type()
          : step.op().equals("events") ? "event" : "fact", "content", content, "sessionId", "corpus", "topicKey", step.key(),
        "payload", payload(step), "validFrom", step.validFrom(), "validTo", step.validTo()));
      JsonNode assertions = memory.path("assertions");
      keep(alias, step.space(), content, memory.path("id").asText(), assertions.get(assertions.size() - 1));
    }

    private void keep(String alias, String space, String content, String memoryId, JsonNode revision) {
      seeds.add(new Seed(alias, profile(space), content));
      stored.put(alias, new Stored(space, memoryId, revision.path("assertionId").asText(), revision.path("revisionId").asText()));
    }

    /**
     * One event of a series, each a word longer than the last. Events of one length would tie in the word ranking, and
     * the daemon breaks ties by ids that differ in every run.
     */
    private static String event(String template, int n) {
      return template.replace("{n}", String.valueOf(n)) + IntStream.range(0, n)
        .mapToObj(i -> " " + PADDING[i % PADDING.length]).collect(Collectors.joining()) + ".";
    }

    /** {@code document} is "title · place", as the citation prints it. */
    private String payload(Step step) {
      Map<String, Object> payload = new LinkedHashMap<>();
      if (step.source() != null) {
        payload.put("origin", Map.of("source_id", step.source(), "harvester", "document", "external_id", step.source() + "-item", "trust", "untrusted"));
      }
      if (step.document() != null) {
        String[] parts = step.document().split(" · ", 2);
        payload.put("citation", Map.of("document_id", parts[0], "title", parts[0], "format", "pdf", "part", 1, "label", parts[1]));
      }
      try {
        return json.writeValueAsString(payload);
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    }

    /** Waits until everything stored so far can be found by its embedding too. */
    private void settle() {
      if (!dirty) return;
      long deadline = System.nanoTime() + TIMEOUT.toNanos();
      for (String space : spaces) {
        while (must("GET", path(space) + "/stats", null).path("vectorizationBacklog").asLong(0) > 0) {
          if (System.nanoTime() > deadline) throw new IllegalStateException("embeddings are not ready after " + TIMEOUT);
          pause(20);
        }
      }
      dirty = false;
    }

    // ---- asking --------------------------------------------------------------------------------------------------

    private Map<String, Object> request(Step step, int tokenBudget, boolean unseen) {
      String known = step.knownAsOf() != null && step.knownAsOf().startsWith("@") ? marks.get(step.knownAsOf().substring(1)) : step.knownAsOf();
      Map<String, Object> body = fields("query", step.query(), "tokenBudget", tokenBudget, "asOf", step.asOf(), "knownAsOf", known,
        "includeSources", step.includeSources(), "excludeSources", step.excludeSources(), "work", step.work(), "paths", step.paths());
      if (unseen) {
        body.put("delivery", "unseen");
        body.put("sessionId", step.session().id());
        body.put("generation", step.session().generation());
      }
      return body;
    }

    private List<Result> query(int index, Step step) {
      List<Result> results = new ArrayList<>();
      int asked = step.budget() == null ? budget : step.budget();
      Session session = step.session();
      Window window = session == null ? null : windows.computeIfAbsent(session.id() + "\0" + session.generation(), _ -> new Window());
      List<RenderedContext> received = window == null ? List.of() : List.copyOf(window.received);

      Reply reply = ask(step, asked, session != null);
      Reply all = step.status() == 200 ? ask(step, MAX_BUDGET, false) : null;
      RenderedContext complete = all == null ? null : parse(all);
      if (all != null) {
        for (JsonNode omission : all.json.path("omissions")) {
          if (omission.path("reason").asText().equals("budget")) throw new IllegalStateException("the evidence doesn't fit the largest budget");
        }
      }
      Answer answer = answer(step, reply, asked);
      Score score = checkCounterparts(step, answer, ContextScorer.score(step, answer, complete, seeds, received));

      int repeated = 0;
      Repeat completeRepeat = null;
      boolean later = false;
      Integer due = null, has = null;
      if (window != null) {
        later = window.turns++ > 0;
        repeated = repeatedTokens(answer.context(), window.claims);
        if (later) {
          Reply again = ask(step, asked, false);
          completeRepeat = new Repeat(repeatedTokens(parse(again), window.claims), again.json.path("tokens").asInt());
        }
        String delivery = reply.json.path("deliveryId").asText("");
        if (!delivery.isEmpty()) {
          String receipt = path(step.space()) + "/context/deliveries/" + delivery;
          if (session.acknowledged()) must("POST", receipt + "/ack", null);
          else must("DELETE", receipt, null);
        }
        // A delivery lost on the way is nobody's omission: its facts are due when they are asked for again.
        if (session.acknowledged()) {
          answer.context().claims().forEach(claim -> window.claims.add(answer.context().identity(claim)));
          window.received.add(answer.context());
          due = step.required().size();
          has = (int) step.required().stream().filter(fact -> ContextScorer.has(window.received, step, fact, seeds)).count();
        }
      }

      // Sessions and refusals have no single packing to compare.
      Packing packing = null;
      Integer recallTokens = null;
      if (session == null && step.status() == 200) {
        // Recall can only answer a question, not a path.
        if (step.query() != null) recallTokens = Tokens.count(must("POST", path(step.space()) + "/recall", recall(step)).toString());
        if (!complete.claims().isEmpty()) packing = packing(step, complete, asked);
      }
      results.add(new Result(scenario.id(), scenario.category(), scenario.partition(), index, step.asked(), Kind.BUDGET, asked,
        answer.outcome(), step.status() == 200 && step.expect() == null, steadyTokens(answer), score, due, has, later, repeated,
        completeRepeat, packing, recallTokens, reply.millis, answer.text()));
      remember(answer);

      if (step.boundary()) {
        int exact = all.json.path("tokens").asInt();
        for (Kind kind : List.of(Kind.EXACT, Kind.BELOW_EXACT)) results.add(boundary(index, step, complete, kind, kind == Kind.EXACT ? exact : exact - 1));
      }
      return results;
    }

    /** At its exact size an answer must be whole. One token less must cost evidence, never the budget or a warning. */
    private Result boundary(int index, Step step, RenderedContext complete, Kind kind, int size) {
      Reply reply = ask(step, size, false);
      Answer answer = answer(step, reply, size);
      Score score = ContextScorer.score(step, answer, complete, seeds, List.of());
      List<String> failures = new ArrayList<>(score.failures());
      boolean whole = answer.context().claims().size() == complete.claims().size();
      if (kind == Kind.EXACT && !whole) failures.add("boundary: the complete answer doesn't fit its own size");
      if (kind == Kind.BELOW_EXACT) {
        if (whole) failures.add("boundary: nothing was left out below the exact size");
        // A single claim that no longer fits leaves an empty answer, or no room even to say so.
        failures.removeIf(failure -> failure.startsWith("blank") || failure.startsWith("wrong_outcome") && complete.claims().size() == 1);
      }
      score = new Score(score.facts(), score.disputed(), score.disputedNoticed(), score.affected(), score.affectedNoticed(),
        score.exposures(), score.order(), failures);
      return new Result(scenario.id(), scenario.category(), scenario.partition(), index, step.asked(), kind, size, answer.outcome(),
        true, answer.tokens(), score, null, null, false, 0, null, null, null, reply.millis, answer.text());
    }

    /** Opens a piece of {@code memory} from the last answer. When the budget is too small, the size named must be exactly enough. */
    private Result expand(int index, Step step) {
      String handle = openHandles.get(step.memory());
      if (handle == null) throw new IllegalStateException("no answer offered a handle for " + step.memory());
      int asked = step.budget() == null ? budget : step.budget();
      Reply reply = send("POST", path(step.space()) + "/context/expand", Map.of("handle", handle, "tokenBudget", asked), TIMEOUT);
      Answer answer = answer(step, reply, asked);
      Score score = ContextScorer.score(step, answer, null, seeds, List.of());
      if (reply.status == 422) {
        int minimum = reply.json.path("minimumBudget").asInt();
        Reply retry = send("POST", path(step.space()) + "/context/expand", Map.of("handle", handle, "tokenBudget", minimum), TIMEOUT);
        if (retry.status != 200 || retry.json.path("tokens").asInt() != minimum) {
          score.failures().add("boundary: the named minimum of " + minimum + " tokens is not the exact size");
        }
      }
      return new Result(scenario.id(), scenario.category(), scenario.partition(), index, "open " + step.memory(), Kind.BUDGET, asked,
        answer.outcome(), step.status() == 200, answer.tokens(), score, null, null, false, 0, null, null, null, reply.millis, answer.text());
    }

    private Packing packing(Step step, RenderedContext complete, int asked) {
      var packed = PrefixBaseline.pack(complete, seeds, asked);
      List<Fact> facts = step.required().stream().map(fact -> {
        boolean delivered = ContextScorer.delivers(packed.context(), fact, seeds);
        boolean qualified = ContextScorer.qualifies(packed.context(), step, fact, seeds);
        return new Fact(fact.key(), delivered, qualified, qualified ? null : delivered ? "unqualified" : "budget");
      }).toList();
      return new Packing(Tokens.count(packed.text()), facts, packed.text());
    }

    private Map<String, Object> recall(Step step) {
      Map<String, Object> body = request(step, 1, false);
      body.remove("tokenBudget");
      body.remove("work");
      body.remove("paths");
      body.put("mode", "EVIDENCE");
      return body;
    }

    /** The answer's size with every memory id at one cost: the ids a remedy cites differ in every run, and so would the size. */
    private static int steadyTokens(Answer answer) {
      return answer.tokens() - Tokens.count(answer.text()) + Tokens.count(MEMORY_ID.matcher(answer.text()).replaceAll("0".repeat(32)));
    }

    private int repeatedTokens(RenderedContext context, Set<String> confirmed) {
      return context.claims().stream().filter(claim -> confirmed.contains(context.identity(claim))).mapToInt(claim -> Tokens.count(claim.rendered())).sum();
    }

    private Reply ask(Step step, int tokenBudget, boolean unseen) {
      return send("POST", path(step.space()) + "/context", request(step, tokenBudget, unseen), TIMEOUT);
    }

    // ---- reading answers -------------------------------------------------------------------------------------------

    private RenderedContext parse(Reply reply) {
      Map<String, String> owners = new LinkedHashMap<>();
      reply.json.path("pieces").forEach(piece -> owners.put(piece.path("handle").asText(), piece.path("owner").asText()));
      String text = reply.json.path("text").asText("");
      RenderedContext context = RenderedContext.parse(text, owners);
      if (context.claims().size() != owners.size()) {
        throw new IllegalStateException(owners.size() + " pieces are listed and " + context.claims().size() + " are in the text:\n" + text);
      }
      return context;
    }

    private Answer answer(Step step, Reply reply, int tokenBudget) {
      List<String> visible = new ArrayList<>(List.of(reply.body));
      values(reply.json, visible);
      if (reply.status != 200) return new Answer(new RenderedContext("", List.of()), "", 0, tokenBudget, "http " + reply.status, visible);
      // Opening every handle is worth it only when there is something to find.
      for (String handle : step.forbidden().isEmpty() ? Set.<String>of() : handles(reply)) {
        Reply opened = open(step, handle);
        visible.add(opened.body);
        values(opened.json, visible);
      }
      RenderedContext context = parse(reply);
      JsonNode status = reply.json.path("deliveryStatus");
      String outcome = !status.isMissingNode() ? status.asText()
        : context.claims().isEmpty() && reply.json.path("omissions").isEmpty() ? "no_match" : "evidence";
      return new Answer(context, reply.json.path("text").asText(), reply.json.path("tokens").asInt(), tokenBudget, outcome, visible);
    }

    /** Every handle the answer gives away: its claims, the other sides of conflicts, and what was left out. */
    private Set<String> handles(Reply reply) {
      Set<String> handles = new LinkedHashSet<>();
      reply.json.path("pieces").forEach(piece -> handles.add(piece.path("handle").asText()));
      reply.json.path("omissions").forEach(omission -> handles.add(omission.path("handle").asText()));
      RenderedContext.OPENED.matcher(reply.json.path("text").asText("")).results().forEach(match -> handles.add(match.group(1)));
      return handles;
    }

    /** A handle opens only in the space that was asked. */
    private Reply open(Step step, String handle) {
      return send("POST", path(step.space()) + "/context/expand", Map.of("handle", handle, "tokenBudget", MAX_BUDGET), TIMEOUT);
    }

    /** Keeps one handle per delivered revision for a later {@code expand}. */
    private void remember(Answer answer) {
      openHandles.clear();
      for (Claim claim : answer.context().claims()) {
        ContextScorer.aliases(claim, seeds).forEach(alias -> openHandles.put(alias, claim.handle()));
      }
    }

    /** The handle in a conflict notice must open the side it names. */
    private Score checkCounterparts(Step step, Answer answer, Score score) {
      for (Claim claim : answer.context().claims()) {
        for (String line : claim.warnings()) {
          if (!CONFLICT.matcher(line).matches()) continue;
          RenderedContext.OPENED.matcher(line).results().forEach(match -> {
            Reply opened = open(step, match.group(1));
            boolean side = opened.status == 200 && parse(opened).claims().stream().flatMap(other -> ContextScorer.aliases(other, seeds).stream())
              .anyMatch(alias -> step.notices().stream().anyMatch(notice -> notice.conflict() && notice.appliesTo(alias)));
            if (!side) score.failures().add("missing_notice: the conflict's other side doesn't open");
          });
        }
      }
      return score;
    }
  }

  // ---- transport ---------------------------------------------------------------------------------------------------

  private static void values(JsonNode node, List<String> into) {
    if (node.isTextual()) into.add(node.asText());
    else node.forEach(child -> values(child, into));
  }

  private static Map<String, Object> fields(Object... pairs) {
    Map<String, Object> fields = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) if (pairs[i + 1] != null) fields.put((String) pairs[i], pairs[i + 1]);
    return fields;
  }

  private JsonNode must(String method, String path, Object body) {
    Reply reply = send(method, path, body, TIMEOUT);
    if (reply.status / 100 != 2) throw new IllegalStateException(method + " " + path + " -> " + reply.status + ": " + reply.body);
    return reply.json;
  }

  private Reply send(String method, String path, Object body, Duration timeout) {
    try {
      var publisher = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
      var request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(timeout).header("Content-Type", "application/json")
        .method(method, publisher).build();
      long start = System.nanoTime();
      var response = http.send(request, HttpResponse.BodyHandlers.ofString());
      double millis = (System.nanoTime() - start) / 1e6;
      return new Reply(response.statusCode(), response.body(), json.readTree(response.body()), millis);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while waiting for the daemon", e);
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", e);
    }
  }
}
