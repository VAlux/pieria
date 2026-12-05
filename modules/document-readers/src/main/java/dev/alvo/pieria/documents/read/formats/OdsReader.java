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
import dev.alvo.pieria.documents.read.support.CellNumbers;
import dev.alvo.pieria.documents.read.support.OdfPackage;
import dev.alvo.pieria.documents.read.support.OdfText;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import dev.alvo.pieria.documents.read.support.TableRenderer;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * OpenDocument spreadsheets ({@code .ods}): each visible sheet through the shared table renderer.
 * A repeated run of cells or rows expands only when it holds a value, and at most
 * {@link ReadLimits#maxRepeat()} times; empty runs are stepped over without being expanded.
 */
public final class OdsReader implements DocumentReader {

  private static final String MIMETYPE = "application/vnd.oasis.opendocument.spreadsheet";
  /** The real column limit of a spreadsheet; a value beyond it is hostile padding. */
  private static final int MAX_COLUMN = 16_384;
  private static final long MAX_REPEAT_ATTRIBUTE = 1 << 20;

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "ods",
          "OpenDocument spreadsheet",
          List.of("ods"),
          List.of(MIMETYPE),
          MIMETYPE,
          false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return OdfPackage.isOdf(probe, MIMETYPE);
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  @Override
  public ReadDocument read(ReadInput input) {
    SafeZip zip = SafeZip.open(input.bytes(), input.limits());
    OdfPackage pkg = OdfPackage.open(zip);
    try {
      List<ReadPart> parts = sheets(pkg.content(), input.limits());
      return new ReadDocument(pkg.title(), pkg.date(), parts);
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  private static List<ReadPart> sheets(byte[] content, ReadLimits limits)
      throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(content);
    CellBudget budget = new CellBudget(limits);
    Set<String> hiddenStyles = new HashSet<>();
    List<ReadPart> parts = new ArrayList<>();
    String styleName = null;
    int tableDepth = 0;
    int skipping = 0; // comments
    String sheetName = null;
    boolean hidden = false;
    List<TableRenderer.Row> rows = null;
    int firstKept = -1;
    int width = 0;
    long rowNumber = 0;
    // the row being read
    List<String> cells = null;
    long rowRepeat = 1;
    long nextColumn = 0;
    boolean rowHasValue = false;
    // the cell being read
    boolean inCell = false;
    long columnRepeat = 1;
    String type = null;
    String value = null;
    String dateValue = null;
    String booleanValue = null;
    String stringValue = null;
    List<String> paragraphs = null;
    StringBuilder paragraph = null;
    int paragraphDepth = 0;

    while (r.hasNext()) {
      int event = r.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        String ns = r.getNamespaceURI();
        String name = r.getLocalName();
        if (OdfPackage.OFFICE.equals(ns) && name.equals("annotation")) {
          skipping++;
        } else if (skipping > 0) {
          continue;
        } else if (OdfPackage.STYLE.equals(ns) && name.equals("style")) {
          styleName = r.getAttributeValue(OdfPackage.STYLE, "name");
        } else if (OdfPackage.STYLE.equals(ns) && name.equals("table-properties")) {
          if (styleName != null
              && "false".equals(r.getAttributeValue(OdfPackage.TABLE, "display"))) {
            hiddenStyles.add(styleName);
          }
        } else if (OdfPackage.TABLE.equals(ns) && name.equals("table")) {
          if (++tableDepth == 1) {
            sheetName = r.getAttributeValue(OdfPackage.TABLE, "name");
            hidden = hiddenStyles.contains(r.getAttributeValue(OdfPackage.TABLE, "style-name"));
            rows = new ArrayList<>();
            firstKept = -1;
            width = 0;
            rowNumber = 0;
            budget.newSheet();
          }
        } else if (tableDepth != 1 || hidden) {
          continue;
        } else if (OdfPackage.TABLE.equals(ns) && name.equals("table-row")) {
          cells = new ArrayList<>();
          rowRepeat = repeat(r, "number-rows-repeated");
          nextColumn = 0;
          rowHasValue = false;
        } else if (cells != null
            && OdfPackage.TABLE.equals(ns)
            && (name.equals("table-cell") || name.equals("covered-table-cell"))) {
          columnRepeat = repeat(r, "number-columns-repeated");
          inCell = name.equals("table-cell");
          if (inCell) {
            type = r.getAttributeValue(OdfPackage.OFFICE, "value-type");
            value = r.getAttributeValue(OdfPackage.OFFICE, "value");
            dateValue = r.getAttributeValue(OdfPackage.OFFICE, "date-value");
            booleanValue = r.getAttributeValue(OdfPackage.OFFICE, "boolean-value");
            stringValue = r.getAttributeValue(OdfPackage.OFFICE, "string-value");
            paragraphs = new ArrayList<>();
            paragraphDepth = 0;
          } else {
            nextColumn += columnRepeat;
          }
        } else if (inCell && OdfPackage.TEXT.equals(ns) && (name.equals("p") || name.equals("h"))) {
          if (paragraphDepth++ == 0) {
            paragraph = new StringBuilder();
          }
        } else if (inCell && paragraphDepth > 0) {
          int before = paragraph.length();
          OdfText.inline(paragraph, r);
          budget.chars(paragraph.length() - before);
        }
      } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
        if (skipping == 0 && inCell && paragraphDepth > 0) {
          int before = paragraph.length();
          OdfText.characters(paragraph, r.getText());
          budget.chars(paragraph.length() - before);
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        String ns = r.getNamespaceURI();
        String name = r.getLocalName();
        if (OdfPackage.OFFICE.equals(ns) && name.equals("annotation")) {
          skipping--;
        } else if (skipping > 0) {
          continue;
        } else if (OdfPackage.STYLE.equals(ns) && name.equals("style")) {
          styleName = null;
        } else if (OdfPackage.TABLE.equals(ns) && name.equals("table")) {
          if (tableDepth-- == 1 && !hidden) {
            if (firstKept >= 0) { // the header names every column of the sheet
              List<String> header = rows.get(firstKept).cells();
              budget.slots(Math.max(0, width - header.size()));
              while (header.size() < width) {
                header.add("");
              }
            }
            parts.addAll(TableRenderer.render(sheetName == null ? "" : sheetName, rows, limits, budget));
          }
        } else if (tableDepth != 1 || hidden) {
          continue;
        } else if (inCell && OdfPackage.TEXT.equals(ns) && (name.equals("p") || name.equals("h"))) {
          if (--paragraphDepth == 0) {
            paragraphs.add(paragraph.toString().strip());
          }
        } else if (inCell && OdfPackage.TABLE.equals(ns) && name.equals("table-cell")) {
          inCell = false;
          String text =
              cellText(type, value, dateValue, booleanValue, stringValue, paragraphs);
          if (text.isBlank()) {
            nextColumn += columnRepeat;
          } else {
            if (columnRepeat > limits.maxRepeat()) {
              throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
            }
            for (long k = 0; k < columnRepeat; k++) {
              long column = nextColumn + k;
              if (column >= MAX_COLUMN) {
                throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
              }
              budget.nonEmpty();
              budget.chars(text.length());
              if (column >= cells.size()) {
                budget.slots(column + 1 - cells.size());
                while (cells.size() <= column) {
                  cells.add("");
                }
              }
              cells.set((int) column, text);
              width = Math.max(width, (int) column + 1);
            }
            nextColumn += columnRepeat;
            rowHasValue = true;
          }
        } else if (cells != null && OdfPackage.TABLE.equals(ns) && name.equals("table-row")) {
          if (!rowHasValue) {
            rowNumber += rowRepeat;
          } else {
            if (rowRepeat > limits.maxRepeat()) {
              throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
            }
            for (long k = 0; k < rowRepeat; k++) {
              long number = rowNumber + k + 1;
              if (number > Integer.MAX_VALUE) {
                throw new UnreadableDocumentException(CellBudget.TOO_LARGE);
              }
              List<String> copy = k == 0 ? cells : new ArrayList<>(cells);
              if (k > 0) { // the first copy was counted while its cells were read
                budget.slots(copy.size());
                for (String cell : copy) {
                  if (!cell.isEmpty()) {
                    budget.nonEmpty();
                    budget.chars(cell.length());
                  }
                }
              }
              if (firstKept < 0) {
                firstKept = rows.size();
              }
              rows.add(new TableRenderer.Row((int) number, copy));
            }
            rowNumber += rowRepeat;
          }
          cells = null;
        }
      }
    }
    return parts;
  }

  /**
   * The repeat count of a run: 1 when absent or below 1, at most a million (more only matters to a
   * run that holds a value, which the limit refuses anyway).
   *
   * @throws UnreadableDocumentException when the attribute is not a number
   */
  private static long repeat(XMLStreamReader r, String attribute) {
    String declared = r.getAttributeValue(OdfPackage.TABLE, attribute);
    if (declared == null) {
      return 1;
    }
    try {
      return Math.min(MAX_REPEAT_ATTRIBUTE, Math.max(1, Long.parseLong(declared.strip())));
    } catch (NumberFormatException notANumber) {
      boolean digits = declared.strip().matches("\\d+");
      if (digits) { // too big for a long
        return MAX_REPEAT_ATTRIBUTE;
      }
      throw new UnreadableDocumentException("the file could not be read", notANumber);
    }
  }

  private static String cellText(
      String type,
      String value,
      String dateValue,
      String booleanValue,
      String stringValue,
      List<String> paragraphs) {
    String text = String.join("\n", paragraphs.stream().filter(p -> !p.isEmpty()).toList());
    if (type == null) {
      return text;
    }
    switch (type) {
      case "float", "percentage", "currency" -> {
        if (value != null && !value.isBlank()) {
          return CellNumbers.display(value);
        }
      }
      case "date" -> {
        if (dateValue != null && !dateValue.isBlank()) {
          return isoDate(dateValue.strip());
        }
      }
      case "boolean" -> {
        if (booleanValue != null) {
          return booleanValue.strip().equalsIgnoreCase("true") ? "TRUE" : "FALSE";
        }
      }
      case "string" -> {
        if (text.isEmpty() && stringValue != null) {
          return stringValue;
        }
      }
      default -> {}
    }
    return text;
  }

  /** A date stays a date, a date-time with a time of day keeps it, anything else is kept as is. */
  private static String isoDate(String value) {
    if (value.indexOf('T') < 0) {
      return value;
    }
    try {
      LocalDateTime moment = LocalDateTime.parse(value);
      return moment.toLocalTime().equals(java.time.LocalTime.MIDNIGHT)
          ? moment.toLocalDate().toString()
          : moment.toString();
    } catch (DateTimeParseException notIso) {
      return value;
    }
  }
}
