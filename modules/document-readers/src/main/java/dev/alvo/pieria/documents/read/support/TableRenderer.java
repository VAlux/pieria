package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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

  /** What the overview says about one column, gathered in a single pass over the rows. */
  private static final class ColumnStats {
    static final int MAX_DISTINCT = 10_000;
    int count;
    boolean allNumbers = true;
    boolean allDates = true;
    String minNumber;
    String maxNumber;
    BigDecimal minValue;
    BigDecimal maxValue;
    String minDate;
    String maxDate;
    final Set<String> distinct = new HashSet<>();
    boolean manyDistinct;

    void add(String value) {
      count++;
      if (!manyDistinct && distinct.add(value) && distinct.size() > MAX_DISTINCT) {
        manyDistinct = true;
        distinct.clear();
      }
      if (allNumbers) {
        BigDecimal number = number(value);
        if (number == null) {
          allNumbers = false;
        } else {
          if (minValue == null || number.compareTo(minValue) < 0) {
            minValue = number;
            minNumber = value;
          }
          if (maxValue == null || number.compareTo(maxValue) > 0) {
            maxValue = number;
            maxNumber = value;
          }
        }
      }
      if (allDates) {
        if (!DATE.matcher(value).matches()) {
          allDates = false;
        } else {
          if (minDate == null || value.compareTo(minDate) < 0) {
            minDate = value;
          }
          if (maxDate == null || value.compareTo(maxDate) > 0) {
            maxDate = value;
          }
        }
      }
    }

    String describe(String header) {
      if (allNumbers) {
        return header + " — numbers from " + minNumber + " to " + maxNumber;
      }
      if (allDates) {
        return header + " — dates from " + minDate + " to " + maxDate;
      }
      return manyDistinct
          ? header + " — more than " + MAX_DISTINCT + " distinct values"
          : header + " — " + distinct.size() + " distinct values";
    }
  }

  /**
   * Render {@code rows}; {@code sheetName} is null for CSV/TSV. Empty rows are dropped and the first
   * remaining row is the header.
   */
  public static List<ReadPart> render(String sheetName, List<Row> rows, ReadLimits limits) {
    return render(sheetName, rows, limits, new CellBudget(limits));
  }

  /**
   * As {@link #render(String, List, ReadLimits)}, counting what is rendered against a budget
   * shared with the other sheets of the same document.
   */
  public static List<ReadPart> render(
      String fullSheetName, List<Row> rows, ReadLimits limits, CellBudget budget) {
    String sheetName = ReadPart.capName(fullSheetName); // labels and locators share the short name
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
    List<String> headers = headers(kept.getFirst().cells(), budget);
    List<Row> data = kept.subList(1, kept.size());
    List<ReadPart> parts = new ArrayList<>();
    parts.addAll(overview(sheetName, headers, kept.getFirst().cells(), data, limits, budget));
    groups(sheetName, headers, data, limits, parts, budget);
    return parts;
  }

  private static List<String> headers(List<String> raw, CellBudget output) {
    List<String> headers = new ArrayList<>();
    Map<String, Integer> seen = new HashMap<>();
    for (int i = 0; i < raw.size(); i++) {
      String name = raw.get(i).strip();
      if (name.isEmpty()) {
        name = "Column " + columnLetters(i);
      }
      int count = seen.merge(name, 1, Integer::sum);
      String header = count == 1 ? name : name + " (" + count + ")";
      output.chars(header.length());
      headers.add(header);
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
      ReadLimits limits,
      CellBudget output) {
    ColumnStats[] stats = new ColumnStats[headers.size()];
    for (int c = 0; c < stats.length; c++) {
      stats[c] = new ColumnStats();
    }
    for (Row row : data) {
      List<String> cells = row.cells();
      for (int c = 0; c < Math.min(cells.size(), stats.length); c++) {
        String value = cells.get(c);
        if (!value.isBlank()) {
          stats[c].add(value.strip());
        }
      }
    }
    var text = new StringBuilder();
    if (sheetName != null) {
      output.chars(sheetName.length() + 8);
      text.append("Sheet: ").append(sheetName).append('\n');
    }
    text.append("Rows: ").append(data.size()).append('\n');
    List<Integer> shown = new ArrayList<>();
    for (int c = 0; c < headers.size(); c++) {
      boolean named = c < rawHeader.size() && !rawHeader.get(c).isBlank();
      if (data.isEmpty() ? named : stats[c].count > 0) { // a column with no value says nothing
        shown.add(c);
      }
    }
    text.append("Columns: ");
    for (int i = 0; i < shown.size(); i++) {
      String header = headers.get(shown.get(i));
      output.chars(header.length() + 2);
      text.append(i == 0 ? "" : ", ").append(header);
    }
    for (int c : shown) {
      String description = stats[c].count == 0
          ? headers.get(c) + " — 0 distinct values"
          : stats[c].describe(headers.get(c));
      output.chars(description.length() + 1);
      text.append('\n').append(description);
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

  private static BigDecimal number(String value) {
    try {
      return new BigDecimal(value);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static void groups(
      String sheetName, List<String> headers, List<Row> data, ReadLimits limits, List<ReadPart> out, CellBudget output) {
    var text = new StringBuilder();
    int first = 0;
    int last = 0;
    int count = 0;
    for (Row row : data) {
      String line = line(row, headers, output);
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

  private static String line(Row row, List<String> headers, CellBudget output) {
    var line = new StringBuilder("Row ").append(row.number()).append(" —");
    output.chars(line.length() + 1);
    boolean firstCell = true;
    for (int c = 0; c < row.cells().size(); c++) {
      String value = row.cells().get(c).strip();
      if (value.isEmpty()) {
        continue;
      }
      String header = c < headers.size() ? headers.get(c) : "Column " + columnLetters(c);
      output.chars(header.length() + value.length() + 3);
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
