package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.SectionParts;
import dev.alvo.pieria.documents.read.support.TextDecoding;
import dev.alvo.pieria.tools.html.HtmlToMarkdown;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.parser.Parser;

/**
 * Web pages: jsoup parses the page, {@link HtmlToMarkdown} turns it into Markdown, and each heading
 * section ({@code h1} to {@code h6}) is one part. Scripts, styles and hidden content never reach the text.
 * jsoup builds the whole tree in memory, a few hundred bytes per element, so a page over
 * {@link ReadLimits#maxMarkupBytes()} or with more than {@link ReadLimits#maxMarkupElements()} start
 * tags is refused before it is parsed.
 */
public final class HtmlReader implements DocumentReader {

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "html",
          "Web page",
          List.of("html", "htm"),
          List.of("text/html", "application/xhtml+xml"),
          "text/html",
          false);
  private static final int SNIFF_BYTES = 1024;
  private static final Pattern DECLARED_CHARSET =
      Pattern.compile(
          "<meta[^>]*?charset\\s*=\\s*[\"']?\\s*([a-z0-9_.:-]+)|<\\?xml[^>]*?encoding\\s*=\\s*[\"']\\s*([a-z0-9_.:-]+)");
  /** Labels this reader decodes itself with the one 8-bit table; anything else takes the default path. */
  private static final Set<String> EIGHT_BIT =
      Set.of(
          "windows-1252", "cp1252", "x-cp1252", "iso-8859-1", "iso8859-1", "iso_8859-1", "latin1",
          "l1", "us-ascii", "ascii", "ansi_x3.4-1968");
  private static final Pattern HEADING_LINE = Pattern.compile("^#{1,6}(\\s|$)");
  private static final Pattern FENCE = Pattern.compile("^(`{3,})");

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    if (!TextDecoding.looksLikeText(probe)) {
      return false;
    }
    String head = probe.headAscii();
    head = head.substring(0, Math.min(head.length(), SNIFF_BYTES));
    String start = withoutBom(head).replace("\0", "").strip().toLowerCase(Locale.ROOT);
    String text = head.replace("\0", "").toLowerCase(Locale.ROOT);
    return start.startsWith("<!doctype html") || start.startsWith("<html") || text.contains("<head");
  }

  private static String withoutBom(String head) {
    for (String bom : List.of("\u00EF\u00BB\u00BF", "\u00FE\u00FF", "\u00FF\u00FE")) {
      if (head.startsWith(bom)) {
        return head.substring(bom.length());
      }
    }
    return head;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    Document page = parse(input.bytes(), input.url() == null ? "" : input.url(), input.limits(), Parser.htmlParser());
    String title = page.title().strip();
    return new ReadDocument(
        title.isEmpty() ? null : title,
        null,
        new CellBudget(input).parts(sections(markdown(page), Map.of(), null, input.limits())));
  }

  /**
   * Markup parsed with {@code parser}, once it is known to fit the markup limits: its bytes, then its
   * markup starts, counted on the decoded text before jsoup builds anything.
   *
   * @throws UnreadableDocumentException when the markup is over a limit
   */
  static Document parse(byte[] bytes, String baseUri, ReadLimits limits, Parser parser) {
    if (bytes.length > limits.maxMarkupBytes()) {
      throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
    }
    String markup = decode(bytes);
    if (markupStarts(markup) > limits.maxMarkupElements()) {
      throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
    }
    return Jsoup.parse(markup, baseUri, parser);
  }

  /**
   * {@code <} followed by a letter, {@code !}, {@code ?} or {@code /}: every element, comment,
   * bogus comment, doctype or end tag jsoup reads starts with one. A text node is what lies between
   * two of them, so the node count jsoup builds is at most about twice this count.
   */
  private static long markupStarts(String markup) {
    long count = 0;
    for (int at = markup.indexOf('<'); at >= 0 && at + 1 < markup.length(); at = markup.indexOf('<', at + 1)) {
      char next = markup.charAt(at + 1);
      if ((next >= 'a' && next <= 'z') || (next >= 'A' && next <= 'Z')
          || next == '!' || next == '?' || next == '/') {
        count++;
      }
    }
    return count;
  }

  /**
   * One part per heading section of {@code markdown}; {@code baseLocator} starts every locator and
   * {@code labelPrefix} (null for none) starts every label.
   */
  static List<ReadPart> sections(
      String markdown, Map<String, Object> baseLocator, String labelPrefix, ReadLimits limits) {
    return SectionParts.of(markdown, baseLocator, labelPrefix, limits.maxPartChars());
  }

  /**
   * The page as Markdown whose only heading-looking lines are the page's own headings: text that
   * merely starts with {@code #} (a paragraph, a line of code) is backslash-escaped so it cannot
   * split a section.
   */
  static String markdown(Document page) {
    for (Node node : textNodes(page)) {
      if (node instanceof TextNode text
          && HEADING_LINE.matcher(text.getWholeText().stripLeading()).find()
          && !inHeadingOrCode(text)) {
        String whole = text.getWholeText();
        int at = whole.length() - whole.stripLeading().length();
        text.text(whole.substring(0, at) + "\\" + whole.substring(at));
      }
    }
    return escapeFencedHeadings(HtmlToMarkdown.convert(page));
  }

  private static List<Node> textNodes(Document page) {
    List<Node> nodes = new java.util.ArrayList<>();
    page.traverse(
        (node, depth) -> {
          if (node instanceof TextNode) {
            nodes.add(node);
          }
        });
    return nodes;
  }

  private static boolean inHeadingOrCode(TextNode text) {
    for (org.jsoup.nodes.Element e = text.parent() instanceof org.jsoup.nodes.Element p ? p : null;
        e != null;
        e = e.parent()) {
      switch (e.normalName()) {
        case "h1", "h2", "h3", "h4", "h5", "h6", "pre", "code", "kbd", "samp" -> {
          return true;
        }
        default -> {}
      }
    }
    return false;
  }

  private static String escapeFencedHeadings(String markdown) {
    StringBuilder out = new StringBuilder(markdown.length());
    String fence = null;
    for (String line : markdown.split("\n", -1)) {
      if (fence == null) {
        Matcher open = FENCE.matcher(line);
        if (open.find()) {
          fence = open.group(1);
        }
      } else if (line.equals(fence)) {
        fence = null;
      } else if (HEADING_LINE.matcher(line).find()) {
        line = "\\" + line;
      }
      out.append(line).append('\n');
    }
    out.setLength(Math.max(0, out.length() - 1));
    return out.toString();
  }

  /** A BOM, else a charset the page declares in its first KB (if we read it), else UTF-8 then Windows-1252. */
  static String decode(byte[] bytes) {
    if (bytes.length >= 2 && isBom(bytes)) {
      return TextDecoding.decode(bytes);
    }
    String head =
        new String(bytes, 0, Math.min(bytes.length, SNIFF_BYTES), java.nio.charset.StandardCharsets.ISO_8859_1)
            .toLowerCase(Locale.ROOT);
    Matcher declared = DECLARED_CHARSET.matcher(head);
    if (declared.find()) {
      String label = declared.group(1) != null ? declared.group(1) : declared.group(2);
      if (EIGHT_BIT.contains(label)) {
        return TextDecoding.decodeWindows1252(bytes);
      }
    }
    return TextDecoding.decode(bytes);
  }

  private static boolean isBom(byte[] b) {
    int x = b[0] & 0xFF;
    int y = b[1] & 0xFF;
    return (x == 0xFE && y == 0xFF) || (x == 0xFF && y == 0xFE) || (x == 0xEF && y == 0xBB);
  }
}
