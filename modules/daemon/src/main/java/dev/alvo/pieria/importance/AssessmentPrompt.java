package dev.alvo.pieria.importance;

import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.domain.importance.AnchorKind;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.tools.PromptTemplateLoader;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Renders the importance-assessment prompt and parses the reply. Both ends are index-addressed and
 * forgiving: a small model reorders, skips and wraps its lines, so a line it got wrong is a
 * {@code null} for that memory and never a failure for the batch.
 */
public final class AssessmentPrompt {

  static final int MAX_CONTENT_CHARS = 800;
  static final int MAX_REASON_WORDS = 12;

  private static final Pattern LINE = Pattern.compile(
    "^(\\d+)[.:)]?\\s+(high|normal|low)\\s+(deadline|scheduled|none)\\s+[\"“”]([^\"“”]*)[\"“”]\\s*(.*)$",
    Pattern.CASE_INSENSITIVE);

  private AssessmentPrompt() {
  }

  public static String render(List<String> priorities, List<AssessmentItem> items) {
    StringBuilder memories = new StringBuilder();
    boolean anyHarvested = false;
    for (int i = 0; i < items.size(); i++) {
      AssessmentItem item = items.get(i);
      if (i > 0) {
        memories.append('\n');
      }
      memories.append(i + 1).append(". [").append(item.type()).append(" · stated ")
        .append(item.statedOn() == null ? "unknown" : item.statedOn().toString()).append(']');
      if (item.harvested()) {
        anyHarvested = true;
        memories.append(" [").append(item.sourceLabel()).append(']');
      }
      memories.append(' ').append(oneLineBounded(item.content()));
    }

    String guidance = anyHarvested
      ? "\n" + PromptTemplateLoader.load("assess-importance-source-guidance").strip() + "\n"
      : "";
    String chain = priorities == null || priorities.isEmpty() ? "(none)" : String.join("\n\n", priorities);

    return PromptTemplateLoader.render("assess-importance", Map.of(
      "priorities", chain, "memories", memories.toString(), "sourceGuidance", guidance));
  }

  /**
   * Parses the reply into a list of exactly {@code expected} entries, {@code null} for every
   * index the reply did not answer usably (missing, malformed, unknown label, out of range, or a
   * repeat of an index already answered).
   */
  public static List<ModelJudgement> parse(String raw, int expected) {
    ModelJudgement[] out = new ModelJudgement[Math.max(expected, 0)];
    if (raw != null) {
      for (String line : raw.split("\\R")) {
        var matcher = LINE.matcher(line.strip());
        if (!matcher.matches()) {
          continue;
        }
        int index = indexOf(matcher.group(1), expected);
        if (index < 0 || out[index] != null) {
          continue;
        }
        AnchorKind kind = AnchorKind.fromWire(matcher.group(3));
        String phrase = kind == AnchorKind.NONE ? "" : matcher.group(4).strip();
        out[index] = new ModelJudgement(Importance.fromWire(matcher.group(2)), kind, phrase,
          cutReason(matcher.group(5)));
      }
    }
    return Arrays.asList(out);
  }

  private static int indexOf(String digits, int expected) {
    try {
      int number = Integer.parseInt(digits);
      return number >= 1 && number <= expected ? number - 1 : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static String cutReason(String reason) {
    String stripped = reason.strip();
    if (stripped.isEmpty()) {
      return null;
    }
    String[] words = stripped.split("\\s+");
    return words.length <= MAX_REASON_WORDS
      ? String.join(" ", words)
      : String.join(" ", Arrays.copyOf(words, MAX_REASON_WORDS));
  }

  private static String oneLineBounded(String content) {
    String line = MemoryOrigin.oneLine(content == null ? "" : content);
    return line.length() <= MAX_CONTENT_CHARS ? line : line.substring(0, MAX_CONTENT_CHARS);
  }
}
