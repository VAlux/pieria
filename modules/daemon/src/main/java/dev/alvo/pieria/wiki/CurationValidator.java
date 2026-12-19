package dev.alvo.pieria.wiki;

import dev.alvo.pieria.wiki.WikiData.Decision;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Checks a model-written curation reply against the batch and the topics it may point at. */
public final class CurationValidator {
  private static final int MAX_TITLE = 80;
  private static final int MAX_REASON = 300;
  private static final double MIN_COVERAGE = 0.5;
  private static final Set<String> ACTIONS = Set.of("topic", "merge", "child", "drop");
  private static final ObjectMapper JSON = new ObjectMapper();

  private CurationValidator() {}

  /**
   * Parses {@code raw} into decisions whose support, hash, time and model the caller fills in. Entries with an id
   * outside {@code batchIds}, an unknown action, a {@code merge} or {@code child} without a known {@code into}, or
   * an {@code into} equal to the id are dropped; the first entry per id wins. A title over 80 characters or with a
   * line break is cleared and the decision kept. A reason is stripped, its line breaks collapsed to spaces and cut
   * to 300 characters; a blank one is cleared.
   *
   * @param knownIds ids a merge or child may point at: every candidate id plus the kept topics
   * @throws WikiException 502 {@code invalid_curation} when the reply does not parse or decides fewer than half of
   *     {@code batchIds}
   */
  public static List<Decision> parse(String raw, Set<String> batchIds, Set<String> knownIds) {
    JsonNode decisions = readDecisions(raw);
    Map<String, Decision> byId = new LinkedHashMap<>();
    for (JsonNode node : decisions) {
      Decision decision = decision(node, batchIds, knownIds);
      if (decision != null) {
        byId.putIfAbsent(decision.subjectId(), decision);
      }
    }
    if (byId.size() < batchIds.size() * MIN_COVERAGE) {
      throw invalid();
    }
    return List.copyOf(new ArrayList<>(byId.values()));
  }

  private static JsonNode readDecisions(String raw) {
    if (raw == null) {
      throw invalid();
    }
    int start = raw.indexOf('{');
    int end = raw.lastIndexOf('}');
    if (start < 0 || end < start) {
      throw invalid();
    }
    try {
      JsonNode root = JSON.readTree(raw.substring(start, end + 1));
      JsonNode decisions = root == null ? null : root.get("decisions");
      if (decisions == null || !decisions.isArray()) {
        throw invalid();
      }
      return decisions;
    } catch (RuntimeException e) {
      throw invalid();
    }
  }

  private static Decision decision(JsonNode node, Set<String> batchIds, Set<String> knownIds) {
    String id = text(node, "id");
    String action = text(node, "action");
    if (id == null || !batchIds.contains(id) || action == null || !ACTIONS.contains(action)) {
      return null;
    }
    String into = text(node, "into");
    if (action.equals("merge") || action.equals("child")) {
      if (into == null || !knownIds.contains(into) || into.equals(id)) {
        return null;
      }
    } else {
      into = null;
    }
    return new Decision(id, action, title(text(node, "title")), into, reason(text(node, "reason")), 0, null, null,
      null);
  }

  /** The reason on one line, at most 300 characters, or null when there is none. */
  private static String reason(String reason) {
    if (reason == null) {
      return null;
    }
    String text = reason.strip().replaceAll("\\s*[\\r\\n]+\\s*", " ");
    if (text.isEmpty()) {
      return null;
    }
    return text.length() > MAX_REASON ? text.substring(0, MAX_REASON) : text;
  }

  private static String title(String title) {
    if (title == null) {
      return null;
    }
    String text = title.strip();
    boolean bad = text.isEmpty() || text.length() > MAX_TITLE || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0
      || title.indexOf('\n') >= 0 || title.indexOf('\r') >= 0;
    return bad ? null : text;
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node == null || !node.isObject() ? null : node.get(field);
    return value != null && value.isString() ? value.asString() : null;
  }

  private static WikiException invalid() {
    return new WikiException(502, "invalid_curation");
  }
}
