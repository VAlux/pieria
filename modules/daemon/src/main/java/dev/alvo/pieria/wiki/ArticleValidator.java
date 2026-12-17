package dev.alvo.pieria.wiki;

import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.tools.StringKit;
import dev.alvo.pieria.wiki.WikiData.LinkTarget;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Repairs a model's article rather than rejecting it: citations written as {@code [^E2, ^E4]} or {@code [[E2]]} are
 * rewritten as footnote references, unknown citations and links are dropped, images and
 * footnote definitions are stripped, and a wrapping code fence is removed. It rejects only an article that is
 * blank or whose prose is mostly uncited. Code spans and fenced code are never touched.
 */
public final class ArticleValidator {
  private static final Logger LOG = LoggerFactory.getLogger(ArticleValidator.class);
  private static final Pattern CITATION = Pattern.compile("\\[\\^([^\\]\\s]+)]");
  private static final Pattern CITED_REF = Pattern.compile("\\[\\^(E\\d+)]");
  private static final Pattern DEFINITION = Pattern.compile("^\\s{0,3}\\[\\^[^\\]]+]:.*");
  private static final Pattern LINK_DEFINITION = Pattern.compile("^\\s{0,3}\\[(?!\\^)[^\\]]+]:\\s*\\S.*");
  private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*](\\([^)]*\\)|\\[[^\\]]*])");
  private static final Pattern REFERENCE_LINK = Pattern.compile("\\[(?!\\^)([^\\]]+)]\\[(?!\\^)[^\\]]*]");
  private static final Pattern AUTOLINK = Pattern.compile("<(https?://[^>\\s]+)>");
  private static final Pattern BARE_URL = Pattern.compile("https?://[^\\s<>)\\]\\u0000]+");
  private static final Pattern WIKI_LINK = Pattern.compile("\\[\\[([^\\]|]+)(?:\\|([^\\]]*))?]]");
  private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)]\\(([^)\\s]+)(?:\\s+\"[^\"]*\")?\\)");
  private static final Pattern CODE_SPAN = Pattern.compile("`[^`]*`");
  private static final Pattern FENCE = Pattern.compile("^\\s{0,3}(`{3,}|~{3,}).*");
  private static final Pattern HEADING = Pattern.compile("^\\s{0,3}#{1,6}(\\s.*)?$");
  private static final Pattern LIST_ITEM = Pattern.compile("^\\s*([-*+]|\\d+[.)])\\s+.*");
  private static final Pattern TABLE_ROW = Pattern.compile("^\\s*\\|.*");
  /** A grouped citation such as {@code [^E2, ^E4]} or {@code [^E2,E4]}, which Markdown would not render. */
  private static final Pattern GROUPED_CITATION = Pattern.compile("\\[\\^(E\\d+(?:\\s*[,;]\\s*\\^?E\\d+)+)]");
  /**
   * A citation written as a wiki link, {@code [[E5]]} or {@code [[E5, E6]]}. Page ids are 32 hex characters, so an
   * evidence ref can never be one.
   */
  private static final Pattern REF_AS_LINK = Pattern.compile("\\[\\[\\s*\\^?(E\\d+(?:\\s*[,;]\\s*\\^?E\\d+)*)\\s*]]");
  private static final Pattern GROUP_SEPARATOR = Pattern.compile("\\s*[,;]\\s*\\^?");
  private static final Pattern WIKI_TARGET = Pattern.compile("\\[[^\\]]*]\\(wiki:[^)]*\\)");
  private static final Pattern NAVIGATION_REST = Pattern.compile("(?s)(\\s|[-*+,;.:|]|\\d+[.)])*");
  /** At most this share of prose blocks, as 2 in 5, may carry no citation. */
  private static final int UNCITED_NUMERATOR = 2;
  private static final int UNCITED_DENOMINATOR = 5;

  private ArticleValidator() {}

  public static String clean(String raw, ArticleInput input) {
    if (raw == null || raw.isBlank()) throw invalid();
    List<String> lines = new ArrayList<>(List.of(unwrap(raw.strip()).split("\n", -1)));
    Set<String> refs = new LinkedHashSet<>();
    input.evidence().forEach(e -> refs.add(e.ref()));

    // Pass 1: drop footnote definitions and images, then citations that name no evidence item.
    List<String> pass1 = new ArrayList<>();
    boolean fenced = false;
    for (String line : lines) {
      if (FENCE.matcher(line).matches()) {
        fenced = !fenced;
        pass1.add(line);
      } else if (fenced) {
        pass1.add(line);
      } else if (!DEFINITION.matcher(line).matches() && !LINK_DEFINITION.matcher(line).matches()) {
        String out = outsideCode(line, s -> citations(IMAGE.matcher(s).replaceAll(""), refs));
        if (!out.isBlank() || line.isBlank()) pass1.add(out);
      }
    }

    // Pass 2: links, resolved against what is actually cited.
    Set<String> cited = citedRefs(String.join("\n", prose(pass1)));
    Map<String, LinkTarget> targets = new LinkedHashMap<>();
    input.links().forEach(t -> targets.put(t.id(), t));
    input.glossary().forEach(t -> targets.putIfAbsent(t.id(), t));
    Set<String> pages = new LinkedHashSet<>();
    input.links().forEach(t -> pages.add(t.id()));
    List<String> citedContent = input.evidence().stream().filter(e -> cited.contains(e.ref()))
      .map(EvidenceItem::content).toList();
    List<String> pass2 = new ArrayList<>();
    fenced = false;
    for (String line : pass1) {
      if (FENCE.matcher(line).matches()) fenced = !fenced;
      pass2.add(fenced || FENCE.matcher(line).matches() ? line
        : outsideCode(line, s -> links(s, targets, pages, citedContent)));
    }

    String body = String.join("\n", pass2).strip();
    verifyProse(body);
    return body;
  }

  /** The evidence refs cited anywhere in {@code body}, in order of first use. */
  public static Set<String> citedRefs(String body) {
    Set<String> found = new LinkedHashSet<>();
    Matcher m = CITED_REF.matcher(body);
    while (m.find()) found.add(m.group(1));
    return found;
  }

  private static String unwrap(String text) {
    String[] lines = text.split("\n", -1);
    if (lines.length < 3 || !lines[0].matches("^```\\s*(markdown|md)?\\s*$") || !lines[lines.length - 1].strip().equals("```")) {
      return text;
    }
    String inner = String.join("\n", List.of(lines).subList(1, lines.length - 1));
    // A fence in the middle means the first one was not wrapping the whole answer.
    return inner.contains("```") ? text : inner.strip();
  }

  private static String citations(String text, Set<String> refs) {
    String linked = REF_AS_LINK.matcher(text).replaceAll(m -> Matcher.quoteReplacement(footnotes(m.group(1))));
    String split = GROUPED_CITATION.matcher(linked).replaceAll(m -> Matcher.quoteReplacement(footnotes(m.group(1))));
    return CITATION.matcher(split).replaceAll(m -> refs.contains(m.group(1)) ? Matcher.quoteReplacement(m.group()) : "");
  }

  /** {@code "E2, ^E4"} as {@code [^E2][^E4]}. */
  private static String footnotes(String refs) {
    return "[^" + String.join("][^", GROUP_SEPARATOR.split(refs.strip())) + "]";
  }

  private static String links(String text, Map<String, LinkTarget> targets, Set<String> pages, List<String> citedContent) {
    String plain = REFERENCE_LINK.matcher(text.replace("\u0000", "")).replaceAll(m -> Matcher.quoteReplacement(m.group(1)));
    String wiki = WIKI_LINK.matcher(plain).replaceAll(m -> {
      String id = m.group(1).strip();
      String label = m.group(2) == null || m.group(2).isBlank() ? null : m.group(2).strip();
      LinkTarget target = targets.get(id);
      String shown = label != null ? label : target != null ? target.title() : id;
      return Matcher.quoteReplacement(pages.contains(id) ? "[" + shown + "](wiki:" + id + ")" : shown);
    });
    // Kept links are set aside behind opaque tokens, so every http(s) URL left afterwards is checked.
    List<String> kept = new ArrayList<>();
    String inline = LINK.matcher(wiki).replaceAll(m -> {
      String url = m.group(2);
      boolean keep = url.startsWith("wiki:") ? pages.contains(url.substring("wiki:".length()))
        : (url.startsWith("http://") || url.startsWith("https://")) && inEvidence(url, citedContent);
      return Matcher.quoteReplacement(keep ? hold(kept, m.group()) : m.group(1));
    });
    String auto = AUTOLINK.matcher(inline).replaceAll(m ->
      Matcher.quoteReplacement(inEvidence(m.group(1), citedContent) ? hold(kept, m.group()) : ""));
    String checked = BARE_URL.matcher(auto).replaceAll(m -> {
      String url = m.group().replaceAll("[.,;:!?_*~]+$", "");
      String tail = m.group().substring(url.length());
      return Matcher.quoteReplacement(inEvidence(url, citedContent) ? m.group() : tail);
    });
    for (int i = 0; i < kept.size(); i++) checked = checked.replace(token(i), kept.get(i));
    return checked;
  }

  private static String hold(List<String> kept, String markdown) {
    kept.add(markdown);
    return token(kept.size() - 1);
  }

  private static String token(int i) {
    return "\u0000" + i + "\u0000";
  }

  private static boolean inEvidence(String url, List<String> citedContent) {
    return citedContent.stream().anyMatch(c -> c != null && c.contains(url));
  }

  private static String outsideCode(String line, UnaryOperator<String> transform) {
    StringBuilder out = new StringBuilder();
    Matcher code = CODE_SPAN.matcher(line);
    int last = 0;
    while (code.find()) {
      out.append(transform.apply(line.substring(last, code.start()))).append(code.group());
      last = code.end();
    }
    return out.append(transform.apply(line.substring(last))).toString();
  }

  /** The lines outside fenced code. */
  private static List<String> prose(List<String> lines) {
    List<String> out = new ArrayList<>();
    boolean fenced = false;
    for (String line : lines) {
      if (FENCE.matcher(line).matches()) fenced = !fenced;
      else if (!fenced) out.add(line);
    }
    return out;
  }

  private enum BlockKind { PARAGRAPH, LIST, TABLE }

  /** One prose unit the citation share is counted over. */
  private static final class Block {
    final BlockKind kind;
    final int indent;
    final StringBuilder text = new StringBuilder();

    Block(BlockKind kind, int indent, String first) {
      this.kind = kind;
      this.indent = indent;
      text.append(first);
    }
  }

  /**
   * Rejects an article with no prose or whose prose blocks are more than 40% uncited. A block is a paragraph, a
   * table, or a list item together with everything nested under it, so a citation on any nested item covers the
   * item it details. A lead-in paragraph ending in a colon right before a list or table, and a block that holds
   * nothing but page links, make no claim and are not counted.
   */
  private static void verifyProse(String body) {
    List<Block> blocks = blocks(body);
    int counted = 0;
    int uncited = 0;
    List<String> samples = new ArrayList<>();
    for (int i = 0; i < blocks.size(); i++) {
      Block block = blocks.get(i);
      String text = block.text.toString();
      if (leadIn(block, i + 1 < blocks.size() ? blocks.get(i + 1) : null) || navigation(text)) continue;
      counted++;
      if (!CITED_REF.matcher(text).find()) {
        uncited++;
        if (samples.size() < 3) samples.add(StringKit.truncate(text.strip(), 80));
      }
    }
    if (counted == 0 || uncited * UNCITED_DENOMINATOR > (long) counted * UNCITED_NUMERATOR) {
      LOG.warn("wiki article rejected: {} of {} prose blocks uncited, e.g. {}", uncited, counted, samples);
      throw invalid();
    }
  }

  private static List<Block> blocks(String body) {
    List<Block> blocks = new ArrayList<>();
    Block current = null;
    // The list item that nested items and indented continuation lines still belong to; blank lines keep it open.
    Block list = null;
    boolean fenced = false;
    for (String line : body.split("\n", -1)) {
      if (FENCE.matcher(line).matches()) {
        fenced = !fenced;
        current = null;
        list = null;
      } else if (fenced) {
        // Code inside a fence is never prose.
      } else if (line.isBlank()) {
        current = null;
      } else if (HEADING.matcher(line).matches()) {
        current = null;
        list = null;
      } else if (LIST_ITEM.matcher(line).matches()) {
        int indent = indent(line);
        if (list != null && indent > list.indent) {
          list.text.append('\n').append(line);
        } else {
          list = new Block(BlockKind.LIST, indent, line);
          blocks.add(list);
        }
        current = list;
      } else if (TABLE_ROW.matcher(line).matches()) {
        if (current == null || current.kind != BlockKind.TABLE) {
          current = new Block(BlockKind.TABLE, 0, "");
          blocks.add(current);
        }
        current.text.append(line);
        list = null;
      } else if (list != null && (current == list || indent(line) > list.indent)) {
        list.text.append('\n').append(line);
        current = list;
      } else if (current != null && current.kind == BlockKind.PARAGRAPH) {
        current.text.append('\n').append(line);
      } else {
        current = new Block(BlockKind.PARAGRAPH, 0, line);
        blocks.add(current);
        list = null;
      }
    }
    return blocks;
  }

  private static boolean leadIn(Block block, Block next) {
    return block.kind == BlockKind.PARAGRAPH && block.text.toString().strip().endsWith(":") && next != null
      && next.kind != BlockKind.PARAGRAPH;
  }

  /** Nothing left once page links, list markers and punctuation are removed. */
  private static boolean navigation(String text) {
    String rest = WIKI_TARGET.matcher(text).replaceAll("");
    return WIKI_TARGET.matcher(text).find() && NAVIGATION_REST.matcher(rest).matches();
  }

  private static int indent(String line) {
    int width = 0;
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == ' ') width++;
      else if (c == '\t') width += 4;
      else break;
    }
    return width;
  }

  private static WikiException invalid() {
    return new WikiException(422, "invalid_article");
  }
}
