package dev.alvo.pieria.retrieval;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Stable source-order addresses. The query changes only the order in which units are tried. */
final class ContextUnits {
  static final String TOKENIZER = "o200k_base";
  private static final Encoding ENCODING = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);
  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
  private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+.+");
  private static final Pattern FENCE = Pattern.compile("^(`{3,}|~{3,}).*");
  private static final Pattern QUALIFIER = Pattern.compile(
    "(?iu)^(?:[-*>_ ]*)(?:except(?:ions?)?|unless|but|however|only|otherwise|if|when|provided|do not|not|never|instead|"
      + "але|якщо|крім|лише|тільки|однак|не)\\b.*");

  static int count(String text) {
    return ENCODING.countTokensOrdinary(text);
  }

  static Set<String> terms(String text) {
    return WORD.matcher(text.toLowerCase(Locale.ROOT)).results().map(match -> match.group())
      .filter(word -> word.length() > 1 && !DeterministicQueryAnalyzer.STOPWORDS.contains(word))
      .collect(Collectors.toSet());
  }

  static int relevance(String text, Set<String> query) {
    return (int) terms(text).stream().filter(query::contains).count();
  }

  // Keep whole paragraphs, including table rows and list items. A heading travels with every
  // paragraph it governs. Never split an unclosed fence, a condition or a Markdown footnote.
  static List<String> split(String text) {
    if (!text.contains("\n") || text.contains("[^") || count(text) <= 160) return List.of(text);
    List<String> parts = new ArrayList<>();
    StringBuilder body = new StringBuilder();
    String[] headings = new String[6];
    String fence = null;
    boolean gap = false;
    for (String line : text.lines().toList()) {
      String stripped = line.strip();
      if (fence != null) {
        body.append(line).append('\n');
        if (stripped.startsWith(fence) && stripped.chars().allMatch(c -> c == stripped.charAt(0))) fence = null;
        continue;
      }
      if (stripped.isEmpty()) {
        gap = true;
        continue;
      }
      var heading = HEADING.matcher(stripped);
      boolean startsSection = heading.matches();
      if (startsSection || gap) {
        if (startsSection || (!body.toString().stripTrailing().endsWith(":") && !QUALIFIER.matcher(stripped).matches())) {
          append(parts, headings, body);
        } else if (!body.isEmpty()) {
          body.append('\n');
        }
        gap = false;
      }
      if (startsSection) {
        int depth = heading.group(1).length();
        headings[depth - 1] = stripped;
        Arrays.fill(headings, depth, headings.length, null);
        continue;
      }
      var start = FENCE.matcher(stripped);
      if (start.matches()) fence = start.group(1);
      body.append(line).append('\n');
    }
    append(parts, headings, body);
    return parts.size() < 2 ? List.of(text) : List.copyOf(parts);
  }

  private static void append(List<String> parts, String[] headings, StringBuilder body) {
    if (body.isEmpty()) return;
    StringBuilder part = new StringBuilder();
    for (String heading : headings) if (heading != null) part.append(heading).append('\n');
    parts.add(part.append(body).toString().stripTrailing());
    body.setLength(0);
  }
}
