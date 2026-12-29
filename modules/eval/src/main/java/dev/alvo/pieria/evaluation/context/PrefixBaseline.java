package dev.alvo.pieria.evaluation.context;

import dev.alvo.pieria.evaluation.context.ContextScorer.Seed;
import dev.alvo.pieria.evaluation.context.RenderedContext.Claim;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The simplest honest way to fit evidence into a budget: whole memories in ranked order until one doesn't fit. It gets
 * the ranking, labels and warnings of the complete answer and pays for all of them, so only the packing differs.
 */
final class PrefixBaseline {
  record Packed(String text, RenderedContext context) {}

  private PrefixBaseline() {
  }

  static Packed pack(RenderedContext complete, List<Seed> seeds, int budget) {
    Map<Seed, Claim> whole = new LinkedHashMap<>();
    for (Claim piece : complete.claims()) {
      Seed seed = seeds.stream().filter(candidate -> candidate.matches(piece)).findFirst()
        .orElseThrow(() -> new IllegalStateException("a ranked claim matches nothing that was stored: " + piece.body()));
      whole.merge(seed, new Claim(piece.handle(), piece.owner(), piece.label().replace(" · partial", ""), seed.content(), piece.warnings()),
        (first, next) -> {
          List<String> warnings = new ArrayList<>(first.warnings());
          warnings.addAll(next.warnings());
          return new Claim(first.handle(), first.owner(), first.label(), first.body(), warnings);
        });
    }
    List<Claim> ranked = List.copyOf(whole.values());
    int fits = 0;
    while (fits < ranked.size() && Tokens.count(render(complete.preamble(), ranked, fits + 1)) <= budget) fits++;
    return new Packed(render(complete.preamble(), ranked, fits),
      new RenderedContext(complete.preamble(), ranked.subList(0, fits)));
  }

  private static String render(String preamble, List<Claim> ranked, int count) {
    List<String> lines = new ArrayList<>();
    if (!preamble.isEmpty()) lines.add(preamble);
    ranked.subList(0, count).forEach(claim -> lines.add(claim.rendered()));
    if (count < ranked.size()) lines.add((ranked.size() - count) + " more");
    return String.join("\n", lines);
  }
}
