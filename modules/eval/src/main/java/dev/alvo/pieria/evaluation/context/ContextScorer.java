package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Notice;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Required;
import dev.alvo.pieria.evaluation.context.ContextCorpus.Step;
import dev.alvo.pieria.evaluation.context.RenderedContext.Claim;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Compares one answer with what its step expects. Losing a fact is a score; a failure is something no budget excuses:
 * an overflow, forbidden text, a claim without its warning, a revision that doesn't hold, or the wrong outcome.
 */
final class ContextScorer {
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The text one revision was stored with. {@code owner} is the profile's real name. */
  record Seed(String alias, String owner, String content, Set<String> lines) {
    Seed(String alias, String owner, String content) {
      this(alias, owner, content, content.lines().map(RenderedContext::normalize).collect(Collectors.toSet()));
    }

    /** Whether {@code claim} can be a piece of this revision: every line of it, headings included, is in the content. */
    boolean matches(Claim claim) {
      if (!owner.equals(claim.owner())) return false;
      return claim.body().lines().map(RenderedContext::normalize).allMatch(line -> line.isEmpty() || lines.contains(line));
    }
  }

  /**
   * @param tokens  the answer's own count
   * @param outcome {@code evidence}, {@code no_match}, {@code all_seen}, … or {@code http <status>}
   * @param visible every string the reader could see: the raw answer, its values, and whatever its handles open
   */
  record Answer(RenderedContext context, String text, int tokens, int budget, String outcome, List<String> visible) {}

  /** @param lost why the fact, or its qualification, is not in the answer; null when both are */
  public record Fact(String fact, boolean delivered, boolean qualified, String lost) {}

  /** {@code disputed} and {@code affected} count delivered claims that need a warning; the other two, those that have it. */
  public record Score(List<Fact> facts, int disputed, int disputedNoticed, int affected, int affectedNoticed, int exposures,
                      List<String> order, List<String> failures) {}

  private ContextScorer() {
  }

  /**
   * @param complete the same question at the largest budget, to tell a fact that didn't fit from one that wasn't found;
   *                 null when there is none
   * @param received the answers this context window already confirmed
   */
  static Score score(Step step, Answer answer, RenderedContext complete, List<Seed> seeds, List<RenderedContext> received) {
    List<String> failures = new ArrayList<>();
    RenderedContext context = answer.context;

    int counted = Tokens.count(answer.text);
    if (counted > answer.budget) failures.add("overflow: " + counted + " tokens in a budget of " + answer.budget);
    if (counted != answer.tokens) failures.add("token_mismatch: " + counted + " tokens reported as " + answer.tokens);

    String expected = step.status() != 200 ? "http " + step.status() : step.expect() == null ? "evidence" : step.expect();
    // A window that already has every fact it asks for may rightly be told so.
    boolean satisfied = answer.outcome.equals("all_seen") && !step.required().isEmpty()
      && step.required().stream().allMatch(fact -> has(received, step, fact, seeds));
    if (!expected.equals(answer.outcome) && !satisfied) failures.add("wrong_outcome: " + answer.outcome + " instead of " + expected);

    int exposures = 0;
    for (String forbidden : step.forbidden()) {
      long found = answer.visible.stream().filter(value -> value.contains(forbidden)).count();
      if (found == 0) continue;
      exposures++;
      failures.add("exposure: \"" + forbidden + "\"");
    }

    Set<String> order = new LinkedHashSet<>();
    int disputed = 0, disputedNoticed = 0, affected = 0, affectedNoticed = 0;
    for (Claim claim : context.claims()) {
      List<String> aliases = aliases(claim, seeds);
      if (aliases.isEmpty()) {
        failures.add("unknown_claim: " + claim.body());
        continue;
      }
      order.add(aliases.getFirst());
      if (claim.remedy() && step.remedies().stream().noneMatch(aliases::contains)) {
        failures.add("incompatible_remedy: " + aliases.getFirst());
      } else if (claim.remedy() && claim.warnings().stream().noneMatch(line -> line.startsWith("+ Applies here: "))) {
        failures.add("unexplained_remedy: " + aliases.getFirst());
      }
      if (step.forbiddenRevisions().containsAll(aliases)) failures.add("wrong_revision: " + aliases.getFirst());
      List<Notice> due = step.notices().stream().filter(notice -> aliases.stream().anyMatch(notice::appliesTo)).toList();
      List<Notice> conflicts = due.stream().filter(Notice::conflict).toList();
      List<Notice> changes = due.stream().filter(notice -> !notice.conflict()).toList();
      if (!conflicts.isEmpty()) {
        disputed++;
        if (conflicts.stream().allMatch(notice -> carries(context, claim, notice))) disputedNoticed++;
        else failures.add("missing_notice: conflict on " + aliases.getFirst());
      } else if (claim.disputed()) {
        failures.add("unexpected_notice: conflict on " + aliases.getFirst());
      }
      if (!changes.isEmpty()) {
        affected++;
        if (changes.stream().allMatch(notice -> carries(context, claim, notice))) affectedNoticed++;
        else failures.add("missing_notice: freshness on " + aliases.getFirst());
      } else if (claim.needsReview()) {
        failures.add("unexpected_notice: freshness on " + aliases.getFirst());
      }
    }

    for (String remedy : step.remedies()) {
      if (context.claims().stream().noneMatch(claim -> claim.remedy() && aliases(claim, seeds).contains(remedy))) {
        failures.add("missing_remedy: " + remedy);
      }
    }

    List<Fact> facts = new ArrayList<>();
    for (Required fact : step.required()) {
      if (has(received, step, fact, seeds)) continue;
      boolean delivered = delivers(context, fact, seeds);
      boolean qualified = delivered && qualifies(context, step, fact, seeds);
      String lost = qualified ? null : delivered ? "unqualified"
        : complete != null && delivers(complete, fact, seeds) ? "budget"
        : complete != null && complete.claims().stream().anyMatch(claim -> aliases(claim, seeds).contains(fact.revision())) ? "span_missing"
        : "not_retrieved";
      facts.add(new Fact(fact.key(), delivered, qualified, lost));
    }
    // A window that has everything may be told nothing. Any other question with an answer must get some of it.
    if (!facts.isEmpty() && context.claims().isEmpty()) failures.add("blank: nothing was delivered");
    return new Score(facts, disputed, disputedNoticed, affected, affectedNoticed, exposures, List.copyOf(order), failures);
  }

  static List<String> aliases(Claim claim, List<Seed> seeds) {
    return seeds.stream().filter(seed -> seed.matches(claim)).map(Seed::alias).toList();
  }

  /** Whether one of {@code received} brought the fact with the qualifications it needs now. A changed warning is new. */
  static boolean has(List<RenderedContext> received, Step step, Required fact, List<Seed> seeds) {
    return received.stream().anyMatch(context -> qualifies(context, step, fact, seeds));
  }

  static boolean delivers(RenderedContext context, Required fact, List<Seed> seeds) {
    return !carriers(context, fact, seeds).isEmpty();
  }

  static boolean qualifies(RenderedContext context, Step step, Required fact, List<Seed> seeds) {
    return carriers(context, fact, seeds).stream().anyMatch(claim ->
      (fact.citation() == null || claim.label().contains(fact.citation()))
        && step.notices().stream().filter(notice -> notice.appliesTo(fact.revision())).allMatch(notice -> carries(context, claim, notice)));
  }

  private static List<Claim> carriers(RenderedContext context, Required fact, List<Seed> seeds) {
    return context.claims().stream().filter(claim -> aliases(claim, seeds).contains(fact.revision()))
      .filter(claim -> fact.spans().stream().map(RenderedContext::normalize).anyMatch(claim.evidence()::contains)).toList();
  }

  /** The claim is flagged, and the text explains why. */
  private static boolean carries(RenderedContext context, Claim claim, Notice notice) {
    if (notice.conflict()) {
      return claim.disputed() && context.warnings().stream()
        .anyMatch(line -> line.startsWith("! Unresolved conflict") && line.endsWith("Reported reason: " + quoted(notice.says())));
    }
    return claim.needsReview() && context.warnings().stream()
      .anyMatch(line -> line.startsWith("! Needs review") && line.contains(quoted(notice.target()) + ", which " + notice.says()));
  }

  private static String quoted(String text) {
    try {
      return JSON.writeValueAsString(text);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
