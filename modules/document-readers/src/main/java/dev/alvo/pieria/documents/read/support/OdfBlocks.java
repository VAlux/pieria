package dev.alvo.pieria.documents.read.support;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

/**
 * Collects the text blocks of OpenDocument text content as the caller steps through the XML:
 * paragraphs, headings (with their outline level) and tables (one {@code cell | cell} line per
 * row). Comments and tracked deletions are left out. Shared by the text and presentation readers.
 */
public final class OdfBlocks {

  /** One block; {@code level} is the heading level 1-6, or 0 for body text. */
  public record Block(int level, String text) {}

  private static final class Paragraph {
    final int level;
    final StringBuilder text = new StringBuilder();

    Paragraph(int level) {
      this.level = level;
    }
  }

  private static final class Table {
    final List<String> rows = new ArrayList<>();
    List<String> cells;
    StringBuilder cell;
  }

  private final List<Block> blocks = new ArrayList<>();
  private final Deque<Paragraph> paragraphs = new ArrayDeque<>();
  private final Deque<Table> tables = new ArrayDeque<>();
  private final CellBudget budget;
  private int skipping;

  /** @param budget charged for every character of paragraph text, against the total limit */
  public OdfBlocks(CellBudget budget) {
    this.budget = budget;
  }

  /** Feed every event of the content, after {@code r.next()}; events of other kinds are ignored. */
  public void accept(XMLStreamReader r) {
    switch (r.getEventType()) {
      case XMLStreamConstants.START_ELEMENT -> start(r);
      case XMLStreamConstants.END_ELEMENT -> end(r);
      case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
        if (skipping == 0 && !paragraphs.isEmpty()) {
          StringBuilder text = paragraphs.peek().text;
          int before = text.length();
          OdfText.characters(text, r.getText());
          budget.chars(text.length() - before);
        }
      }
      default -> {}
    }
  }

  /** The number of blocks collected so far. */
  public int size() {
    return blocks.size();
  }

  /** Removes and returns the blocks from index {@code from} on. */
  public List<Block> drain(int from) {
    List<Block> tail = blocks.subList(from, blocks.size());
    List<Block> taken = new ArrayList<>(tail);
    tail.clear();
    return taken;
  }

  private static boolean isSkipped(XMLStreamReader r) {
    String ns = r.getNamespaceURI();
    String name = r.getLocalName();
    return (OdfPackage.OFFICE.equals(ns) && name.equals("annotation"))
        || (OdfPackage.TEXT.equals(ns) && name.equals("tracked-changes"));
  }

  private void start(XMLStreamReader r) {
    if (isSkipped(r)) {
      skipping++;
      return;
    }
    if (skipping > 0) {
      return;
    }
    String ns = r.getNamespaceURI();
    String name = r.getLocalName();
    if (OdfPackage.TEXT.equals(ns)) {
      switch (name) {
        case "p" -> paragraphs.push(new Paragraph(0));
        case "h" -> paragraphs.push(new Paragraph(outlineLevel(r)));
        default -> {
          if (!paragraphs.isEmpty()) {
            StringBuilder text = paragraphs.peek().text;
            int before = text.length();
            OdfText.inline(text, r);
            budget.chars(text.length() - before);
          }
        }
      }
    } else if (OdfPackage.TABLE.equals(ns)) {
      switch (name) {
        case "table" -> tables.push(new Table());
        case "table-row" -> {
          if (!tables.isEmpty()) {
            tables.peek().cells = new ArrayList<>();
          }
        }
        case "table-cell" -> {
          if (!tables.isEmpty()) {
            tables.peek().cell = new StringBuilder();
          }
        }
        default -> {}
      }
    }
  }

  private void end(XMLStreamReader r) {
    if (isSkipped(r)) {
      skipping--;
      return;
    }
    if (skipping > 0) {
      return;
    }
    String ns = r.getNamespaceURI();
    String name = r.getLocalName();
    if (OdfPackage.TEXT.equals(ns) && (name.equals("p") || name.equals("h"))) {
      endParagraph();
    } else if (OdfPackage.TABLE.equals(ns)) {
      switch (name) {
        case "table-cell" -> {
          Table t = tables.peek();
          if (t != null && t.cells != null && t.cell != null) {
            t.cells.add(t.cell.toString().strip());
            t.cell = null;
          }
        }
        case "table-row" -> {
          Table t = tables.peek();
          if (t != null && t.cells != null) {
            if (t.cells.stream().anyMatch(c -> !c.isEmpty())) {
              t.rows.add(String.join(" | ", t.cells));
            }
            t.cells = null;
          }
        }
        case "table" -> endTable();
        default -> {}
      }
    }
  }

  private static int outlineLevel(XMLStreamReader r) {
    String declared = r.getAttributeValue(OdfPackage.TEXT, "outline-level");
    int level = 1;
    if (declared != null) {
      try {
        level = Integer.parseInt(declared.strip());
      } catch (NumberFormatException notANumber) {
        level = 1;
      }
    }
    return Math.min(6, Math.max(1, level));
  }

  private void endParagraph() {
    if (paragraphs.isEmpty()) {
      return;
    }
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
    blocks.add(
        paragraph.level > 0
            ? new Block(paragraph.level, text.replace('\n', ' '))
            : new Block(0, text));
  }

  private void endTable() {
    if (tables.isEmpty()) {
      return;
    }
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
      blocks.add(new Block(0, String.join("\n", table.rows)));
    }
  }
}
