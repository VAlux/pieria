package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.OoxmlPackage;
import dev.alvo.pieria.documents.read.support.SafeXml;
import dev.alvo.pieria.documents.read.support.SafeZip;
import dev.alvo.pieria.documents.read.support.TableRenderer;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Excel ({@code .xlsx}, {@code .xlsm}): each visible sheet through the shared table renderer. Cached
 * formula values are read, date-formatted numbers become ISO dates, macros are never read.
 */
public final class XlsxReader implements DocumentReader {

  private static final String WORKBOOK = "xl/workbook.xml";
  private static final String SHARED_STRINGS = "xl/sharedStrings.xml";
  private static final String STYLES = "xl/styles.xml";
  private static final String TOO_LARGE = "the file is too large to read safely";
  private static final Set<Integer> BUILT_IN_DATE_FORMATS = new HashSet<>();
  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
  private static final double MAX_SERIAL = 2_958_465; // 9999-12-31

  static {
    for (int id = 14; id <= 22; id++) {
      BUILT_IN_DATE_FORMATS.add(id);
    }
    for (int id = 45; id <= 47; id++) {
      BUILT_IN_DATE_FORMATS.add(id);
    }
  }

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "xlsx",
          "Spreadsheet",
          List.of("xlsx", "xlsm"),
          List.of(
              "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
              "application/vnd.ms-excel.sheet.macroEnabled.12"),
          "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
          false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return OoxmlPackage.isOoxml(probe, "/" + WORKBOOK);
  }

  @Override
  public boolean signatureOnly() {
    return true;
  }

  private record SheetRef(String name, String path) {}

  private record Workbook(boolean date1904, List<SheetRef> sheets) {}

  /** Counts non-empty cells and characters across the workbook, and row slots within a sheet. */
  private static final class Budget {
    final long max;
    final long maxChars;
    long nonEmpty;
    long chars;
    long slots;

    Budget(ReadLimits limits) {
      this.max = limits.maxCells();
      this.maxChars = limits.maxTotalBytes();
    }

    void newSheet() {
      slots = 0;
    }

    void nonEmpty() {
      if (++nonEmpty > max) {
        throw new UnreadableDocumentException(TOO_LARGE);
      }
    }

    void slots(int count) {
      slots += count;
      if (slots > max) {
        throw new UnreadableDocumentException(TOO_LARGE);
      }
    }

    void chars(int count) {
      chars += count;
      if (chars > maxChars) {
        throw new UnreadableDocumentException(TOO_LARGE);
      }
    }
  }

  @Override
  public ReadDocument read(ReadInput input) {
    ReadLimits limits = input.limits();
    SafeZip zip = SafeZip.open(input.bytes(), limits);
    byte[] workbookXml = zip.bytes(WORKBOOK);
    if (workbookXml == null) {
      throw new UnreadableDocumentException("the file could not be read");
    }
    OoxmlPackage pkg = OoxmlPackage.open(zip);
    try {
      Workbook workbook = workbook(workbookXml, pkg.relationships(WORKBOOK));
      Budget budget = new Budget(limits);
      List<String> shared = sharedStrings(zip.bytes(SHARED_STRINGS), budget);
      Styles styles = styles(zip.bytes(STYLES));
      List<ReadPart> parts = new ArrayList<>();
      for (SheetRef sheet : workbook.sheets()) {
        byte[] xml = zip.bytes(sheet.path());
        if (xml == null) {
          continue;
        }
        budget.newSheet();
        List<TableRenderer.Row> rows = rows(xml, shared, styles, workbook.date1904(), budget);
        parts.addAll(TableRenderer.render(sheet.name(), rows, limits));
      }
      return new ReadDocument(pkg.title(), pkg.modified(), parts);
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  private static Workbook workbook(byte[] xml, Map<String, String> relationships)
      throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(xml);
    boolean date1904 = false;
    List<SheetRef> sheets = new ArrayList<>();
    while (r.hasNext()) {
      if (r.next() != XMLStreamConstants.START_ELEMENT) {
        continue;
      }
      if (r.getLocalName().equals("workbookPr")) {
        String flag = r.getAttributeValue(null, "date1904");
        date1904 = "1".equals(flag) || "true".equalsIgnoreCase(flag);
      } else if (r.getLocalName().equals("sheet")) {
        String name = r.getAttributeValue(null, "name");
        String state = r.getAttributeValue(null, "state");
        String path = relationships.get(relationshipId(r));
        if (name != null && path != null && (state == null || state.equals("visible"))) {
          sheets.add(new SheetRef(name, path));
        }
      }
    }
    return new Workbook(date1904, sheets);
  }

  /** The {@code r:id} attribute, whichever relationships namespace (transitional or strict) it uses. */
  private static String relationshipId(XMLStreamReader r) {
    for (int i = 0; i < r.getAttributeCount(); i++) {
      if (r.getAttributeLocalName(i).equals("id") && r.getAttributeNamespace(i) != null
          && !r.getAttributeNamespace(i).isEmpty()) {
        return r.getAttributeValue(i);
      }
    }
    return null;
  }

  private static List<String> sharedStrings(byte[] xml, Budget budget) throws XMLStreamException {
    List<String> strings = new ArrayList<>();
    if (xml == null) {
      return strings;
    }
    XMLStreamReader r = SafeXml.open(xml);
    while (r.hasNext()) {
      if (r.next() == XMLStreamConstants.START_ELEMENT && r.getLocalName().equals("si")) {
        String item = stringItem(r, "si");
        budget.chars(item.length());
        strings.add(item);
      }
    }
    return strings;
  }

  /** The text of a {@code si} or {@code is} element: its runs joined, phonetic text left out. */
  private static String stringItem(XMLStreamReader r, String end) throws XMLStreamException {
    StringBuilder text = new StringBuilder();
    int phonetic = 0;
    while (r.hasNext()) {
      int event = r.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        if (r.getLocalName().equals("rPh")) {
          phonetic++;
        } else if (r.getLocalName().equals("t")) {
          String t = r.getElementText();
          if (phonetic == 0) {
            text.append(t);
          }
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        if (r.getLocalName().equals("rPh")) {
          phonetic--;
        } else if (r.getLocalName().equals(end) && phonetic == 0) {
          break;
        }
      }
    }
    return text.toString();
  }

  /** Per cell-format index (the {@code s} attribute): is it a date format? */
  private record Styles(List<Boolean> dateByXf) {
    boolean isDate(int xf) {
      return xf >= 0 && xf < dateByXf.size() && dateByXf.get(xf);
    }
  }

  private static Styles styles(byte[] xml) throws XMLStreamException {
    List<Boolean> dateByXf = new ArrayList<>();
    if (xml == null) {
      return new Styles(dateByXf);
    }
    Map<Integer, String> custom = new HashMap<>();
    boolean inCellXfs = false;
    XMLStreamReader r = SafeXml.open(xml);
    while (r.hasNext()) {
      int event = r.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        String name = r.getLocalName();
        if (name.equals("numFmt")) {
          String id = r.getAttributeValue(null, "numFmtId");
          String code = r.getAttributeValue(null, "formatCode");
          if (id != null && code != null) {
            custom.put(parseInt(id), code);
          }
        } else if (name.equals("cellXfs")) {
          inCellXfs = true;
        } else if (name.equals("xf") && inCellXfs) {
          int id = parseInt(r.getAttributeValue(null, "numFmtId"));
          String code = custom.get(id);
          dateByXf.add(code != null ? isDateFormat(code) : BUILT_IN_DATE_FORMATS.contains(id));
        }
      } else if (event == XMLStreamConstants.END_ELEMENT && r.getLocalName().equals("cellXfs")) {
        inCellXfs = false;
      }
    }
    return new Styles(dateByXf);
  }

  /** A format is a date format when a date or time letter occurs outside quotes, escapes and brackets. */
  static boolean isDateFormat(String code) {
    for (int i = 0; i < code.length(); i++) {
      char c = code.charAt(i);
      switch (c) {
        case '"' -> {
          int close = code.indexOf('"', i + 1);
          i = close < 0 ? code.length() : close;
        }
        case '[' -> {
          int close = code.indexOf(']', i + 1);
          i = close < 0 ? code.length() : close;
        }
        case '\\', '_', '*' -> i++;
        case 'y', 'Y', 'm', 'M', 'd', 'D', 'h', 'H', 's', 'S' -> {
          return true;
        }
        default -> {}
      }
    }
    return false;
  }

  private static int parseInt(String value) {
    if (value == null) {
      return -1;
    }
    try {
      return Integer.parseInt(value.strip());
    } catch (NumberFormatException notANumber) {
      return -1;
    }
  }

  private static List<TableRenderer.Row> rows(
      byte[] xml, List<String> shared, Styles styles, boolean date1904, Budget budget)
      throws XMLStreamException {
    XMLStreamReader r = SafeXml.open(xml);
    List<TableRenderer.Row> rows = new ArrayList<>();
    List<String> current = null;
    int rowNumber = 0;
    int nextColumn = 0;
    int width = 0;
    int firstKept = -1;
    while (r.hasNext()) {
      int event = r.next();
      if (event == XMLStreamConstants.START_ELEMENT && r.getLocalName().equals("row")) {
        int declared = parseInt(r.getAttributeValue(null, "r"));
        rowNumber = declared > 0 ? declared : rowNumber + 1;
        nextColumn = 0;
        current = new ArrayList<>();
      } else if (event == XMLStreamConstants.START_ELEMENT
          && r.getLocalName().equals("c")
          && current != null) {
        int column = columnOf(r.getAttributeValue(null, "r"), nextColumn);
        nextColumn = column + 1;
        String value = cell(r, shared, styles, date1904);
        if (!value.isBlank()) {
          budget.nonEmpty();
          budget.chars(value.length());
          if (column >= current.size()) {
            budget.slots(column + 1 - current.size());
            while (current.size() <= column) {
              current.add("");
            }
          }
          current.set(column, value);
          width = Math.max(width, column + 1);
        }
      } else if (event == XMLStreamConstants.END_ELEMENT
          && r.getLocalName().equals("row")
          && current != null) {
        if (!current.isEmpty()) {
          if (firstKept < 0) {
            firstKept = rows.size();
          }
          rows.add(new TableRenderer.Row(rowNumber, current));
        }
        current = null;
      }
    }
    if (firstKept >= 0) { // the header names every column of the sheet, including empty ones
      List<String> header = rows.get(firstKept).cells();
      budget.slots(Math.max(0, width - header.size()));
      while (header.size() < width) {
        header.add("");
      }
    }
    return rows;
  }

  /** Zero-based column of a reference such as {@code C14}; the next column when it has none. */
  private static int columnOf(String reference, int fallback) {
    if (reference == null) {
      return fallback;
    }
    int column = 0;
    int letters = 0;
    while (letters < reference.length() && Character.isLetter(reference.charAt(letters))) {
      column = column * 26 + (Character.toUpperCase(reference.charAt(letters)) - 'A' + 1);
      letters++;
      if (letters > 3) {
        return fallback;
      }
    }
    return letters == 0 ? fallback : Math.min(column, 16_384) - 1;
  }

  /** Reads one {@code c} element to its end and returns its display text. */
  private static String cell(XMLStreamReader r, List<String> shared, Styles styles, boolean date1904)
      throws XMLStreamException {
    String type = r.getAttributeValue(null, "t");
    int style = parseInt(r.getAttributeValue(null, "s"));
    String value = null;
    String inline = null;
    while (r.hasNext()) {
      int event = r.next();
      if (event == XMLStreamConstants.START_ELEMENT) {
        if (r.getLocalName().equals("v")) {
          value = r.getElementText();
        } else if (r.getLocalName().equals("is")) {
          inline = stringItem(r, "is");
        }
      } else if (event == XMLStreamConstants.END_ELEMENT && r.getLocalName().equals("c")) {
        break;
      }
    }
    if ("inlineStr".equals(type)) {
      return inline == null ? "" : inline;
    }
    if (value == null) {
      return "";
    }
    return switch (type == null ? "n" : type) {
      case "s" -> {
        int index = parseInt(value);
        yield index >= 0 && index < shared.size() ? shared.get(index) : "";
      }
      case "b" -> value.strip().equals("1") ? "TRUE" : "FALSE";
      case "str", "e", "d" -> value;
      default -> number(value, styles.isDate(style), date1904);
    };
  }

  private static String number(String text, boolean date, boolean date1904) {
    double value;
    try {
      value = Double.parseDouble(text.strip());
    } catch (NumberFormatException notANumber) {
      return text;
    }
    if (Double.isNaN(value) || Double.isInfinite(value)) {
      return text;
    }
    if (date && value >= 0 && value < MAX_SERIAL) {
      return isoDate(value, date1904);
    }
    return general(value);
  }

  /** Like Excel's General format: 15 significant digits, plain notation in [1e-9, 1e15). */
  private static String general(double value) {
    if (value == 0) {
      return "0";
    }
    BigDecimal rounded = new BigDecimal(value).round(new MathContext(15)).stripTrailingZeros();
    double magnitude = Math.abs(value);
    if (magnitude >= 1e-9 && magnitude < 1e15) {
      return rounded.toPlainString();
    }
    String digits = rounded.unscaledValue().abs().toString();
    int exponent = digits.length() - rounded.scale() - 1;
    String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
    return (value < 0 ? "-" : "") + mantissa + "E" + (exponent < 0 ? "-" : "+") + Math.abs(exponent);
  }

  /** Serial day count to {@code yyyy-MM-dd}, or {@code yyyy-MM-ddTHH:mm} when it has a time of day. */
  private static String isoDate(double serial, boolean date1904) {
    LocalDate epoch = date1904 ? LocalDate.of(1904, 1, 1) : LocalDate.of(1899, 12, 30);
    LocalDateTime moment = epoch.atStartOfDay().plusMinutes(Math.round(serial * 1440));
    return moment.toLocalTime().equals(java.time.LocalTime.MIDNIGHT)
        ? moment.toLocalDate().toString()
        : DATE_TIME.format(moment);
  }
}
