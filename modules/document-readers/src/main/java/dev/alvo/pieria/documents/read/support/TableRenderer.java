package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns table rows into parts: one overview part describing the columns, then groups of rows
 * rendered as {@code Row n — header: value; …}. Shared by the CSV/TSV and spreadsheet readers.
 */
public final class TableRenderer {

  private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}(T.*)?");
  private static final String DASH = "–";

  /** One row; {@code number} is the 1-based row number in the source. */
  public record Row(int number, List<String> cells) {}

  private TableRenderer() {}

  /**
   * Render {@code rows}; {@code sheetName} is null for CSV/TSV. Empty rows are dropped and the first
   * remaining row is the header.
   */
  public static List<ReadPart> render(String sheetName, List<Row> rows, ReadLimits limits) {
    List<Row> kept = new ArrayList<>();
    long cells = 0;
    for (Row row : rows) {
      long filled = row.cells().stream().filter(c -> !c.isBlank()).count();
      if (filled == 0) {
        continue;
      }
      cells += filled;
      if (cells > limits.maxCells()) {
        throw new UnreadableDocumentException("the file is too large to read safely");
      }
      kept.add(row);
    }
    if (kept.isEmpty()) {
      return List.of();
    }
    List<String> headers = headers(kept.getFirst().cells());
    List<Row> data = kept.subList(1, kept.size());
    List<ReadPart> parts = new ArrayList<>();
    parts.addAll(overview(sheetName, headers, kept.getFirst().cells(), data, limits));
    groups(sheetName, headers, data, limits, parts);
    return parts;
  }

  private static List<String> headers(List<String> raw) {
    List<String> headers = new ArrayList<>();
    Map<String, Integer> seen = new HashMap<>();
    for (int i = 0; i < raw.size(); i++) {
      String name = raw.get(i).strip();
      if (name.isEmpty()) {
        name = "Column " + columnLetters(i);
      }
      int count = seen.merge(name, 1, Integer::sum);
      headers.add(count == 1 ? name : name + " (" + count + ")");
    }
    return headers;
  }

  private static String columnLetters(int index) {
    var letters = new StringBuilder();
    for (int n = index; n >= 0; n = n / 26 - 1) {
      letters.insert(0, (char) ('A' + n % 26));
    }
    return letters.toString();
  }

  private static List<ReadPart> overview(
      String sheetName,
      List<String> headers,
      List<String> rawHeader,
      List<Row> data,
      ReadLimits limits) {
    var text = new StringBuilder();
    if (sheetName != null) {
      text.append("Sheet: ").append(sheetName).append('\n');
    }
    text.append("Rows: ").append(data.size()).append('\n');
    List<Integer> shown = new ArrayList<>();
    for (int c = 0; c < headers.size(); c++) {
      boolean named = c < rawHeader.size() && !rawHeader.get(c).isBlank();
      if (data.isEmpty() ? named : !column(data, c).isEmpty()) { // a column with no value says nothing
        shown.add(c);
      }
    }
    text.append("Columns: ").append(shown.stream().map(headers::get).collect(Collectors.joining(", ")));
    for (int c : shown) {
      text.append('\n').append(describe(headers.get(c), column(data, c)));
    }
    List<ReadPart> parts = new ArrayList<>();
    for (String piece : SectionSplitter.pack(text.toString(), limits.maxPartChars())) {
      if (piece.isBlank()) {
        continue;
      }
      Map<String, Object> locator = locator(sheetName);
      locator.put("overview", true);
      parts.add(new ReadPart(locator, label(sheetName, "overview"), piece.strip()));
    }
    return parts;
  }

  private static List<String> column(List<Row> data, int index) {
    List<String> values = new ArrayList<>();
    for (Row row : data) {
      if (index < row.cells().size() && !row.cells().get(index).isBlank()) {
        values.add(row.cells().get(index).strip());
      }
    }
    return values;
  }

  private static String describe(String header, List<String> values) {
    if (!values.isEmpty() && values.stream().allMatch(TableRenderer::isNumber)) {
      String min = values.getFirst();
      String max = values.getFirst();
      for (String v : values) {
        if (new BigDecimal(v).compareTo(new BigDecimal(min)) < 0) {
          min = v;
        }
        if (new BigDecimal(v).compareTo(new BigDecimal(max)) > 0) {
          max = v;
        }
      }
      return header + " — numbers from " + min + " to " + max;
    }
    if (!values.isEmpty() && values.stream().allMatch(v -> DATE.matcher(v).matches())) {
      String min = values.stream().min(String::compareTo).orElseThrow();
      String max = values.stream().max(String::compareTo).orElseThrow();
      return header + " — dates from " + min + " to " + max;
    }
    Set<String> distinct = new LinkedHashSet<>(values);
    return header + " — " + distinct.size() + " distinct values";
  }

  private static boolean isNumber(String value) {
    try {
      new BigDecimal(value);
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static void groups(
      String sheetName, List<String> headers, List<Row> data, ReadLimits limits, List<ReadPart> out) {
    var text = new StringBuilder();
    int first = 0;
    int last = 0;
    int count = 0;
    for (Row row : data) {
      String line = line(row, headers);
      if (line.length() > limits.maxPartChars()) {
        if (count > 0) {
          out.add(group(sheetName, first, last, text));
          text.setLength(0);
          count = 0;
        }
        for (String piece : splitLine(line, limits.maxPartChars())) {
          out.add(group(sheetName, row.number(), row.number(), new StringBuilder(piece)));
        }
        continue;
      }
      boolean full =
          count >= limits.rowsPerPart()
              || (count > 0 && text.length() + 1 + line.length() > limits.maxPartChars());
      if (full) {
        out.add(group(sheetName, first, last, text));
        text.setLength(0);
        count = 0;
      }
      if (count == 0) {
        first = row.number();
      } else {
        text.append('\n');
      }
      text.append(line);
      last = row.number();
      count++;
    }
    if (count > 0) {
      out.add(group(sheetName, first, last, text));
    }
  }

  /** Cut between {@code "; "}-separated cells where possible, hard-cutting one giant cell. */
  private static List<String> splitLine(String line, int limit) {
    List<String> pieces = new ArrayList<>();
    var current = new StringBuilder();
    for (String cell : line.split("(?<=; )")) {
      if (current.length() + cell.length() > limit && !current.isEmpty()) {
        pieces.add(current.toString().strip());
        current.setLength(0);
      }
      String rest = cell;
      while (rest.length() > limit) {
        pieces.add(rest.substring(0, limit).strip());
        rest = rest.substring(limit);
      }
      current.append(rest);
    }
    if (!current.isEmpty()) {
      pieces.add(current.toString().strip());
    }
    pieces.removeIf(String::isEmpty);
    return pieces;
  }

  private static ReadPart group(String sheetName, int first, int last, StringBuilder text) {
    Map<String, Object> locator = locator(sheetName);
    locator.put("firstRow", first);
    locator.put("lastRow", last);
    return new ReadPart(locator, label(sheetName, "rows " + first + DASH + last), text.toString());
  }

  private static String line(Row row, List<String> headers) {
    var line = new StringBuilder("Row ").append(row.number()).append(" —");
    boolean firstCell = true;
    for (int c = 0; c < row.cells().size(); c++) {
      String value = row.cells().get(c).strip();
      if (value.isEmpty()) {
        continue;
      }
      String header = c < headers.size() ? headers.get(c) : "Column " + columnLetters(c);
      line.append(firstCell ? " " : "; ").append(header).append(": ").append(value);
      firstCell = false;
    }
    return line.toString();
  }

  private static Map<String, Object> locator(String sheetName) {
    Map<String, Object> locator = new LinkedHashMap<>();
    if (sheetName != null) {
      locator.put("sheet", sheetName);
    }
    return locator;
  }

  private static String label(String sheetName, String what) {
    return sheetName == null ? what : "sheet " + sheetName + ", " + what;
  }
}
