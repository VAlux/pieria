package dev.alvo.pieria.wiki;

import dev.alvo.pieria.wiki.WikiData.Section;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Checks a model-written outline against the page subjects and repairs what can be repaired. */
public final class OutlineValidator {
  static final String OTHER_TOPICS = "Other topics";
  private static final int MAX_TITLE = 80;
  private static final int MAX_DEPTH = 2;
  private static final double MIN_COVERAGE = 0.5;
  private static final ObjectMapper JSON = new ObjectMapper();

  private OutlineValidator() {}

  /**
   * Parses {@code raw}. Unknown and duplicate ids are dropped (the first placement wins), empty sections
   * are dropped, sections deeper than two levels are folded into their level-2 parent, and unplaced ids
   * go to "Other topics".
   *
   * @throws WikiException 422 {@code invalid_outline} if the JSON does not parse, a title is invalid or
   *     fewer than half the ids are placed
   */
  public static List<Section> parse(String raw, Set<String> pageIds) {
    JsonNode root = readRoot(raw);
    if (pageIds.isEmpty()) {
      return List.of();
    }
    Set<String> placed = new LinkedHashSet<>();
    List<Section> sections = new ArrayList<>();
    for (JsonNode node : array(root.get("sections"))) {
      Section section = section(node, 1, pageIds, placed);
      if (section != null) {
        sections.add(section);
      }
    }
    if (placed.size() < pageIds.size() * MIN_COVERAGE) {
      throw invalid();
    }
    List<String> unplaced = pageIds.stream().filter(id -> !placed.contains(id)).toList();
    if (!unplaced.isEmpty()) {
      sections.add(new Section(OTHER_TOPICS, unplaced, List.of()));
    }
    return List.copyOf(sections);
  }

  private static JsonNode readRoot(String raw) {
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
      if (root == null || !root.isObject() || !root.get("sections").isArray()) {
        throw invalid();
      }
      return root;
    } catch (RuntimeException e) {
      throw invalid();
    }
  }

  private static Section section(JsonNode node, int depth, Set<String> pageIds, Set<String> placed) {
    String title = title(node);
    List<String> ids = new ArrayList<>();
    place(node.get("subjects"), pageIds, placed, ids);
    List<Section> children = new ArrayList<>();
    for (JsonNode child : array(node.get("sections"))) {
      if (depth < MAX_DEPTH) {
        Section nested = section(child, depth + 1, pageIds, placed);
        if (nested != null) {
          children.add(nested);
        }
      } else {
        title(child);
        flatten(child, pageIds, placed, ids);
      }
    }
    return ids.isEmpty() && children.isEmpty() ? null : new Section(title, List.copyOf(ids), List.copyOf(children));
  }

  private static void flatten(JsonNode node, Set<String> pageIds, Set<String> placed, List<String> into) {
    place(node.get("subjects"), pageIds, placed, into);
    for (JsonNode child : array(node.get("sections"))) {
      title(child);
      flatten(child, pageIds, placed, into);
    }
  }

  private static void place(JsonNode subjects, Set<String> pageIds, Set<String> placed, List<String> into) {
    for (JsonNode id : array(subjects)) {
      if (id.isString() && pageIds.contains(id.asString()) && placed.add(id.asString())) {
        into.add(id.asString());
      }
    }
  }

  private static String title(JsonNode node) {
    JsonNode title = node == null ? null : node.get("title");
    if (title == null || !title.isString()) {
      throw invalid();
    }
    String text = title.asString().strip();
    if (text.isEmpty() || text.length() > MAX_TITLE || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
      throw invalid();
    }
    return text;
  }

  private static Iterable<JsonNode> array(JsonNode node) {
    return node != null && node.isArray() ? node : List.of();
  }

  private static WikiException invalid() {
    return new WikiException(422, "invalid_outline");
  }
}
