package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.TableRenderer;
import dev.alvo.pieria.documents.read.support.TableRenderer.Row;
import dev.alvo.pieria.documents.read.support.TextDecoding;
import java.util.ArrayList;
import java.util.List;

/** CSV and TSV: an RFC 4180 parser feeding the shared {@link TableRenderer}. */
public final class DelimitedTextReader implements DocumentReader {

  private static final DocumentFormat CSV =
      new DocumentFormat(
          "csv", "CSV table", List.of("csv"), List.of("text/csv"), "text/csv", false);
  private static final DocumentFormat TSV =
      new DocumentFormat(
          "tsv",
          "TSV table",
          List.of("tsv"),
          List.of("text/tab-separated-values"),
          "text/tab-separated-values",
          false);

  private final DocumentFormat format;
  private final boolean detectDelimiter;

  private DelimitedTextReader(DocumentFormat format, boolean detectDelimiter) {
    this.format = format;
    this.detectDelimiter = detectDelimiter;
  }

  public static DelimitedTextReader csv() {
    return new DelimitedTextReader(CSV, true);
  }

  public static DelimitedTextReader tsv() {
    return new DelimitedTextReader(TSV, false);
  }

  @Override
  public DocumentFormat format() {
    return format;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return TextDecoding.looksLikeText(probe);
  }

  @Override
  public ReadDocument read(ReadInput input) {
    String text = TextDecoding.decode(input.bytes());
    char delimiter = detectDelimiter ? detectDelimiter(text) : '\t';
    List<Row> rows = parse(text, delimiter, input.limits().maxCells());
    return new ReadDocument(null, null, TableRenderer.render(null, rows, input.limits(), new CellBudget(input)));
  }

  /** {@code ;} when the first record has more {@code ;} than {@code ,} fields, else {@code ,}. */
  private static char detectDelimiter(String text) {
    int commas = 0;
    int semicolons = 0;
    boolean quoted = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '"') {
        quoted = !quoted;
      } else if (!quoted) {
        if (c == '\n' || c == '\r') {
          break;
        } else if (c == ',') {
          commas++;
        } else if (c == ';') {
          semicolons++;
        }
      }
    }
    return semicolons > commas ? ';' : ',';
  }

  private static UnreadableDocumentException tooLarge() {
    return new UnreadableDocumentException("the file is too large to read safely");
  }

  private static List<Row> parse(String text, char delimiter, long maxCells) {
    long fields = 0;
    List<Row> rows = new ArrayList<>();
    List<String> cells = new ArrayList<>();
    var field = new StringBuilder();
    boolean quoted = false;
    boolean pending = false;
    int number = 1;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quoted) {
        if (c == '"') {
          if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
            field.append('"');
            i++;
          } else {
            quoted = false;
          }
        } else {
          field.append(c);
        }
      } else if (c == '"' && field.isEmpty()) {
        quoted = true;
        pending = true;
      } else if (c == delimiter) {
        cells.add(field.toString());
        if (++fields > maxCells) {
          throw tooLarge();
        }
        field.setLength(0);
        pending = true;
      } else if (c == '\n' || c == '\r') {
        if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
          i++;
        }
        if (pending || !field.isEmpty()) {
          cells.add(field.toString());
        if (++fields > maxCells) {
          throw tooLarge();
        }
        }
        rows.add(new Row(number++, cells));
        cells = new ArrayList<>();
        field.setLength(0);
        pending = false;
      } else {
        field.append(c);
      }
    }
    if (pending || !field.isEmpty()) {
      cells.add(field.toString());
        if (++fields > maxCells) {
          throw tooLarge();
        }
      rows.add(new Row(number, cells));
    }
    return rows;
  }
}
