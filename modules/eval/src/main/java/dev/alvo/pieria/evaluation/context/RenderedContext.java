package dev.alvo.pieria.evaluation.context;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * An answer's text taken apart into its claims, as an agent reads it. Everything is read from the text; the metadata only
 * says which handles are claims and who owns them.
 *
 * @param preamble limitations printed before the first claim
 */
record RenderedContext(String preamble, List<Claim> claims) {
  private static final Pattern FOOTER = Pattern.compile("^(?:\\d+ more(?: · memory_get\\(.*)?|(?:previous|next) · memory_get\\(\"[^\"]+\"\\))$");
  static final Pattern OPENED = Pattern.compile("memory_get\\(\"([^\"]+)\"\\)");
  private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s.*");

  /** @param label the bracketed text before the handle; {@code warnings} the lines printed under the claim, why a remedy applies among them */
  record Claim(String handle, String owner, String label, String body, List<String> warnings) {
    boolean disputed() {
      return flagged("disputed");
    }

    boolean needsReview() {
      return flagged("needs review");
    }

    /** Offered for the caller's work, not found by search. */
    boolean remedy() {
      return flagged("remedy");
    }

    private boolean flagged(String flag) {
      return (label + " · ").contains(" · " + flag + " · ");
    }

    /** What can answer a question: the text without its headings, with spacing normalized. */
    String evidence() {
      return normalize(body.lines().filter(line -> !HEADING.matcher(line.strip()).matches()).collect(Collectors.joining("\n")));
    }

    /** The claim as it costs a reader, wherever its warnings are printed. */
    String rendered() {
      return header() + body + warnings.stream().map(line -> "\n" + line).collect(Collectors.joining());
    }

    String header() {
      return "[" + label + " · " + handle + "] ";
    }

  }

  /** Every warning in the text. One explained under an earlier claim is not repeated under a later one. */
  List<String> warnings() {
    return claims.stream().flatMap(claim -> claim.warnings.stream()).toList();
  }

  /**
   * {@code claim} and its qualifications without the handles, which differ in every answer. A flagged claim counts every
   * warning in the text as its own, because one explained under an earlier claim isn't repeated.
   */
  String identity(Claim claim) {
    String qualified = claim.disputed() || claim.needsReview() ? String.join("\n", warnings()) : "";
    return String.join("\0", claim.owner, claim.label, normalize(claim.body), OPENED.matcher(qualified).replaceAll("memory_get"));
  }

  static String normalize(String text) {
    return text.strip().replaceAll("\\s+", " ");
  }

  static RenderedContext parse(String text, Map<String, String> ownersByHandle) {
    List<Claim> claims = new ArrayList<>();
    StringBuilder preamble = new StringBuilder();
    StringBuilder body = null;
    for (String line : text.split("\n", -1)) {
      String handle = !line.startsWith("[") ? null : ownersByHandle.keySet().stream()
        .filter(candidate -> line.contains(" · " + candidate + "] ")).findFirst().orElse(null);
      if (handle != null) {
        finish(claims, body);
        int end = line.indexOf(" · " + handle + "] ");
        claims.add(new Claim(handle, ownersByHandle.get(handle), line.substring(1, end), "", new ArrayList<>()));
        body = new StringBuilder(line.substring(end + handle.length() + 5));
      } else if (FOOTER.matcher(line).matches()) {
        continue;
      } else if (body == null) {
        preamble.append(preamble.isEmpty() ? "" : "\n").append(line);
      } else if (line.startsWith("! ") || line.startsWith("+ ")) {
        claims.getLast().warnings.add(line);
      } else {
        body.append('\n').append(line);
      }
    }
    finish(claims, body);
    return new RenderedContext(preamble.toString(), List.copyOf(claims));
  }

  private static void finish(List<Claim> claims, StringBuilder body) {
    if (body == null) return;
    Claim open = claims.removeLast();
    claims.add(new Claim(open.handle, open.owner, open.label, body.toString(), List.copyOf(open.warnings)));
  }
}
