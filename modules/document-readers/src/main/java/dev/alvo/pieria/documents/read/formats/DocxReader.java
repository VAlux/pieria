package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.OoxmlPackage;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import dev.alvo.pieria.documents.read.support.SectionParts;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Word ({@code .docx}, {@code .docm}): {@code word/document.xml} as Markdown, headings as {@code #},
 * tables as {@code cell | cell} rows; one part per heading section. Macros are never read.
 */
public final class DocxReader implements DocumentReader {

  private static final String MAIN_PART = "word/document.xml";
  private static final String STYLES = "word/styles.xml";
  private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
  private static final String MC = "http://schemas.openxmlformats.org/markup-compatibility/2006";
  private static final Pattern HEADING_NAME = Pattern.compile("heading\\s*(\\d)");
  private static final Pattern MARKDOWN_HEADING = Pattern.compile("(?m)^(#{1,6}\\s)");

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "docx",
          "Word document",
          List.of("docx", "docm"),
          List.of(
              "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
              "application/vnd.ms-word.document.macroEnabled.12"),
          "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
          false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return OoxmlPackage.isOoxml(probe, "/" + MAIN_PART);
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    SafeZip zip = SafeZip.open(input.bytes(), input.limits());
    byte[] document = zip.bytes(MAIN_PART);
    if (document == null) {
      throw new UnreadableDocumentException("the file could not be read");
    }
    OoxmlPackage pkg = OoxmlPackage.open(zip);
    try {
      String markdown = markdown(document, headingLevels(zip.bytes(STYLES)));
      return new ReadDocument(
          pkg.title(),
          pkg.modified(),
          new CellBudget(input).parts(SectionParts.of(markdown, input.limits().maxPartChars())));
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  /** Style id to heading level (1-6), from the style names; {@code Title} counts as level 1. */
  private static Map<String, Integer> headingLevels(byte[] styles) {
    Map<String, Integer> levels = new HashMap<>();
    if (styles == null) {
      return levels;
    }
    try {
      XMLStreamReader r = SafeXml.open(styles);
      String styleId = null;
      while (r.hasNext()) {
        int event = r.next();
        if (event == XMLStreamConstants.START_ELEMENT && isW(r, "style")) {
          styleId = r.getAttributeValue(W, "styleId");
        } else if (event == XMLStreamConstants.START_ELEMENT && isW(r, "name") && styleId != null) {
          int level = levelOfName(r.getAttributeValue(W, "val"));
          if (level > 0) {
            levels.put(styleId, level);
          }
        } else if (event == XMLStreamConstants.END_ELEMENT && isW(r, "style")) {
          styleId = null;
        }
      }
    } catch (XMLStreamException | UnreadableDocumentException unreadableStyles) {
      // Styles only refine headings; the style ids are still tried on their own.
    }
    return levels;
  }

  private static int levelOfName(String name) {
    if (name == null) {
      return 0;
    }
    String lower = name.strip().toLowerCase(Locale.ROOT);
    if (lower.equals("title")) {
      return 1;
    }
    Matcher m = HEADING_NAME.matcher(lower);
    return m.matches() ? Math.min(6, Math.max(1, Integer.parseInt(m.group(1)))) : 0;
  }

  private static boolean isW(XMLStreamReader r, String local) {
    return local.equals(r.getLocalName()) && W.equals(r.getNamespaceURI());
  }

  private static final class Paragraph {
    String styleId;
    final StringBuilder text = new StringBuilder();
  }

  private static final class Table {
    final List<String> rows = new ArrayList<>();
    List<String> cells;
    StringBuilder cell;
  }

  private static String markdown(byte[] xml, Map<String, Integer> styleLevels)
      throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(xml);
    List<String> blocks = new ArrayList<>();
    Deque<Paragraph> paragraphs = new ArrayDeque<>();
    Deque<Table> tables = new ArrayDeque<>();
    int fallback = 0;
    while (r.hasNext()) {
      int event = r.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        String ns = r.getNamespaceURI();
        String name = r.getLocalName();
        if (MC.equals(ns) && name.equals("Fallback")) {
          fallback++;
        } else if (fallback > 0 || !W.equals(ns)) {
          continue;
        }
        switch (name) {
          case "p" -> paragraphs.push(new Paragraph());
          case "pStyle" -> {
            if (!paragraphs.isEmpty()) {
              paragraphs.peek().styleId = r.getAttributeValue(W, "val");
            }
          }
          case "t" -> {
            String text = r.getElementText();
            if (!paragraphs.isEmpty()) {
              paragraphs.peek().text.append(text);
            }
          }
          case "tab" -> {
            if (!paragraphs.isEmpty() && inRun(r)) {
              paragraphs.peek().text.append(' ');
            }
          }
          case "br", "cr" -> {
            if (!paragraphs.isEmpty()) {
              paragraphs.peek().text.append('\n');
            }
          }
          case "tbl" -> tables.push(new Table());
          case "tr" -> {
            if (!tables.isEmpty()) {
              tables.peek().cells = new ArrayList<>();
            }
          }
          case "tc" -> {
            if (!tables.isEmpty()) {
              tables.peek().cell = new StringBuilder();
            }
          }
          default -> {}
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        String ns = r.getNamespaceURI();
        String name = r.getLocalName();
        if (MC.equals(ns) && name.equals("Fallback")) {
          fallback--;
          continue;
        }
        if (fallback > 0 || !W.equals(ns)) {
          continue;
        }
        switch (name) {
          case "p" -> endParagraph(paragraphs, tables, blocks, styleLevels);
          case "tc" -> {
            Table t = tables.peek();
            if (t != null && t.cells != null && t.cell != null) {
              t.cells.add(t.cell.toString().strip());
              t.cell = null;
            }
          }
          case "tr" -> {
            Table t = tables.peek();
            if (t != null && t.cells != null) {
              t.rows.add(String.join(" | ", t.cells));
              t.cells = null;
            }
          }
          case "tbl" -> endTable(tables, blocks);
          default -> {}
        }
      }
    }
    return String.join("\n\n", blocks);
  }

  /** A {@code w:tab} in a run is a tab character; one inside {@code w:tabs} is a stop definition. */
  private static boolean inRun(XMLStreamReader r) {
    return r.getAttributeCount() == 0 || r.getAttributeValue(W, "val") == null;
  }

  private static void endParagraph(
      Deque<Paragraph> paragraphs,
      Deque<Table> tables,
      List<String> blocks,
      Map<String, Integer> styleLevels) {
    Paragraph paragraph = paragraphs.pop();
    String text = paragraph.text.toString().strip();
    if (text.isEmpty()) {
      return;
    }
    if (!paragraphs.isEmpty()) { // a text box inside another paragraph
      paragraphs.peek().text.append(' ').append(text);
      return;
    }
    Table table = tables.peek();
    if (table != null && table.cell != null) {
      if (!table.cell.isEmpty()) {
        table.cell.append(' ');
      }
      table.cell.append(text.replace('\n', ' '));
      return;
    }
    int level = headingLevel(paragraph.styleId, styleLevels);
    if (level > 0) {
      blocks.add("#".repeat(level) + " " + text.replace('\n', ' '));
    } else {
      blocks.add(escapeHeadings(text));
    }
  }

  /** Backslash-escape any line that would read as a Markdown heading, so only real headings split. */
  private static String escapeHeadings(String text) {
    return MARKDOWN_HEADING.matcher(text).replaceAll("\\\\$1");
  }

  private static void endTable(Deque<Table> tables, List<String> blocks) {
    Table table = tables.pop();
    if (table.rows.isEmpty()) {
      return;
    }
    Table outer = tables.peek();
    if (outer != null && outer.cell != null) { // a nested table folds into its cell
      if (!outer.cell.isEmpty()) {
        outer.cell.append(' ');
      }
      outer.cell.append(String.join("; ", table.rows));
    } else {
      blocks.add(escapeHeadings(String.join("\n", table.rows)));
    }
  }

  private static int headingLevel(String styleId, Map<String, Integer> styleLevels) {
    if (styleId == null) {
      return 0;
    }
    Integer level = styleLevels.get(styleId);
    return level != null ? level : levelOfName(styleId);
  }
}
