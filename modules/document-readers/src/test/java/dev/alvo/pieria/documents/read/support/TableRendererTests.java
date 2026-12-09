package dev.alvo.pieria.documents.read.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.support.TableRenderer.Row;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TableRendererTests {

  /** A table read on its own, from a file large enough that only the total limit applies. */
  private static List<ReadPart> render(String sheetName, List<Row> rows, ReadLimits limits) {
    return TableRenderer.render(sheetName, rows, limits, budget(limits));
  }

  private static CellBudget budget(ReadLimits limits) {
    return new CellBudget(limits, limits.maxTotalBytes());
  }


  private static Row row(int n, String... cells) {
    return new Row(n, List.of(cells));
  }

  @Test
  void overviewThenRowGroupsWithHeaders() {
    var rows =
        List.of(
            row(1, "Client", "Amount", "Due"),
            row(2, "Acme", "1200", "2026-12-10"),
            row(3, "Bolt", "80", ""));
    var parts = render("Q3", rows, ReadLimits.standard());
    assertThat(parts.get(0).label()).isEqualTo("sheet Q3, overview");
    assertThat(parts.get(0).locator()).containsEntry("sheet", "Q3").containsEntry("overview", true);
    assertThat(parts.get(0).text())
        .contains("Sheet: Q3")
        .contains("Rows: 2")
        .contains("Columns: Client, Amount, Due")
        .contains("Client — 2 distinct values")
        .contains("Amount — numbers from 80 to 1200")
        .contains("Due — dates from 2026-12-10 to 2026-12-10");
    assertThat(parts.get(1).label()).isEqualTo("sheet Q3, rows 2–3");
    assertThat(parts.get(1).locator())
        .containsEntry("sheet", "Q3")
        .containsEntry("firstRow", 2)
        .containsEntry("lastRow", 3);
    assertThat(parts.get(1).text())
        .isEqualTo(
            "Row 2 — Client: Acme; Amount: 1200; Due: 2026-12-10\nRow 3 — Client: Bolt; Amount: 80");
  }

  @Test
  void groupsAtMostRowsPerPart() {
    List<Row> rows = new ArrayList<>(List.of(row(1, "A")));
    for (int i = 2; i <= 121; i++) {
      rows.add(row(i, "v" + i));
    }
    var parts = render("S", rows, ReadLimits.standard().withRowsPerPart(50));
    assertThat(parts.stream().skip(1).map(ReadPart::label))
        .containsExactly("sheet S, rows 2–51", "sheet S, rows 52–101", "sheet S, rows 102–121");
  }

  @Test
  void groupsAlsoCloseBeforeExceedingTheCharacterLimit() {
    List<Row> rows = new ArrayList<>(List.of(row(1, "A")));
    for (int i = 2; i <= 40; i++) {
      rows.add(row(i, "x".repeat(500)));
    }
    var parts = render(null, rows, ReadLimits.standard());
    assertThat(parts.size()).isGreaterThan(3);
    assertThat(parts).allSatisfy(p -> assertThat(p.text().length()).isLessThanOrEqualTo(7_000));
  }

  @Test
  void blankAndDuplicateHeaders() {
    var parts =
        render(
            null,
            List.of(row(1, "", "Name", "Name"), row(2, "a", "b", "c")),
            ReadLimits.standard());
    assertThat(parts.get(0).text()).contains("Columns: Column A, Name, Name (2)");
    assertThat(parts.get(1).text()).isEqualTo("Row 2 — Column A: a; Name: b; Name (2): c");
  }

  @Test
  void skipsLeadingEmptyRows() {
    var parts =
        render(
            "S",
            List.of(row(1), row(2, "", " "), row(3, "H"), row(4, "x")),
            ReadLimits.standard());
    assertThat(parts.get(1).label()).isEqualTo("sheet S, rows 4–4");
    assertThat(parts.get(0).text()).contains("Columns: H");
  }

  @Test
  void csvHasNoSheetInLabels() {
    var parts =
        render(
            null,
            List.of(row(1, "A", "B"), row(2, "x", "1"), row(3, "y", "2")),
            ReadLimits.standard());
    assertThat(parts.get(0).label()).isEqualTo("overview");
    assertThat(parts.get(0).text()).doesNotContain("Sheet:");
    assertThat(parts.get(0).locator()).doesNotContainKey("sheet");
    assertThat(parts.get(1).label()).isEqualTo("rows 2–3");
  }

  @Test
  void tooManyCellsIsUnreadable() {
    var limits = new ReadLimits(10, 1, 1, 1, 3, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
    assertThatThrownBy(
            () ->
                render(
                    null, List.of(row(1, "a", "b"), row(2, "c", "d")), limits))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @Test
  void noRowsYieldsNoParts() {
    assertThat(render(null, List.of(row(1)), ReadLimits.standard())).isEmpty();
  }

  @Test
  void aWideRowIsSplitAcrossPartsWithoutLosingACell() {
    List<String> header = new ArrayList<>();
    List<String> values = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      header.add("H" + i);
      values.add("v" + i + "-" + "x".repeat(400));
    }
    var parts =
        render(
            null, List.of(new Row(1, header), new Row(2, values)), ReadLimits.standard());
    var rowParts = parts.stream().filter(p -> p.label().startsWith("rows")).toList();
    assertThat(rowParts.size()).isGreaterThan(1);
    assertThat(rowParts).allSatisfy(p -> assertThat(p.label()).isEqualTo("rows 2–2"));
    assertThat(rowParts)
        .allSatisfy(p -> assertThat(p.text().length()).isLessThanOrEqualTo(7_000));
    String all = String.join(" ", rowParts.stream().map(ReadPart::text).toList());
    for (int i = 0; i < 30; i++) {
      assertThat(all).contains("H" + i + ": v" + i + "-");
    }
    assertThat(all.chars().filter(c -> c == 'x').count()).isEqualTo(30 * 400);
  }

  @Test
  void aSingleGiantCellIsHardCut() {
    var parts =
        render(
            null,
            List.of(row(1, "A"), row(2, "y".repeat(20_000))),
            ReadLimits.standard());
    var rowParts = parts.stream().filter(p -> p.label().startsWith("rows")).toList();
    assertThat(rowParts.stream().mapToLong(p -> p.text().chars().filter(c -> c == 'y').count()).sum())
        .isEqualTo(20_000);
    assertThat(rowParts)
        .allSatisfy(p -> assertThat(p.text().length()).isLessThanOrEqualTo(7_000));
  }

  @Test
  void aLongOverviewSplitsIntoFurtherOverviewParts() {
    List<String> header = new ArrayList<>();
    List<String> values = new ArrayList<>();
    for (int i = 0; i < 400; i++) {
      header.add("Column-number-" + i);
      values.add("v");
    }
    var parts =
        render(
            null, List.of(new Row(1, header), new Row(2, values)), ReadLimits.standard());
    var overview = parts.stream().filter(p -> p.label().equals("overview")).toList();
    assertThat(overview.size()).isGreaterThan(1);
    assertThat(overview).allSatisfy(p -> assertThat(p.locator()).containsEntry("overview", true));
    String all = String.join("\n", overview.stream().map(ReadPart::text).toList());
    assertThat(all).contains("Column-number-399 — 1 distinct values");
  }

  @Test
  void columnsWithNoValuesAreLeftOutOfTheOverview() {
    var rows = List.of(row(1, "Name", "Unused", "Note"), row(2, "Acme", "", "x"), row(3, "Bolt", " ", "y"));
    String overview = render("S", rows, ReadLimits.standard()).get(0).text();
    assertThat(overview).contains("Columns: Name, Note").doesNotContain("Unused");
  }

  private static ReadLimits tiny(long maxChars) {
    ReadLimits standard = ReadLimits.standard();
    return new ReadLimits(
        standard.maxZipEntries(),
        standard.maxEntryBytes(),
        maxChars,
        standard.maxRepeat(),
        standard.maxCells(),
        standard.maxPartChars(),
        standard.rowsPerPart(),
        standard.maxExpansion(),
        standard.minTextChars(),
        standard.maxMarkupBytes(),
        standard.maxMarkupElements(),
        standard.maxPageGlyphs(),
        standard.maxPageContentBytes());
  }

  @Test
  void headerNamesRepeatedInEveryRowLineAreBudgeted() {
    String header = "H".repeat(7_000);
    var rows = new ArrayList<Row>();
    rows.add(row(1, header, "b"));
    for (int i = 2; i < 200; i++) {
      rows.add(row(i, "v", "w"));
    }
    assertThatThrownBy(() -> render("S", rows, tiny(100_000)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessageContaining("too large");
    assertThat(render("S", rows, ReadLimits.standard())).isNotEmpty();
  }

  @Test
  void aGiantHeaderIsRefusedBeforeAnythingLargeIsBuilt() {
    var rows = List.of(row(1, "H".repeat(1_000_000), "b"), row(2, "v", "w"));
    assertThatThrownBy(() -> render("S", rows, tiny(10_000)))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void aWideTableWithManyRowsIsDescribedQuickly() {
    int columns = 2_000;
    int count = 500;
    var rows = new ArrayList<Row>();
    String[] header = new String[columns];
    for (int c = 0; c < columns; c++) {
      header[c] = "c" + c;
    }
    rows.add(new Row(1, List.of(header)));
    for (int r = 2; r <= count; r++) {
      String[] cells = new String[columns];
      java.util.Arrays.fill(cells, "");
      cells[r % columns] = String.valueOf(r);
      rows.add(new Row(r, List.of(cells)));
    }
    long start = System.nanoTime();
    var parts = render("S", rows, ReadLimits.standard());
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000);
    assertThat(parts.get(0).text()).contains("c2 — numbers from 2 to 2");
  }

  @Test
  void distinctValueTrackingIsBounded() {
    var rows = new ArrayList<Row>();
    rows.add(row(1, "Id"));
    for (int i = 2; i < 10_100; i++) {
      rows.add(row(i, "v" + i));
    }
    String overview = render("S", rows, ReadLimits.standard()).get(0).text();
    assertThat(overview).contains("Id — more than 10000 distinct values");
  }

  @Test
  void renderedTextIsCountedAcrossSheetsSharingABudget() {
    var rows = new ArrayList<Row>();
    rows.add(row(1, "Name", "Value"));
    for (int i = 2; i < 60; i++) {
      rows.add(row(i, "item" + i, "value" + i));
    }
    ReadLimits limits = tiny(10_000);
    assertThat(render("One", rows, limits)).isNotEmpty(); // each sheet alone fits
    CellBudget workbook = budget(limits);
    assertThatThrownBy(
            () -> {
              for (String sheet : List.of("One", "Two", "Three", "Four", "Five")) {
                TableRenderer.render(sheet, rows, limits, workbook);
              }
            })
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessageContaining("too large");
  }

  @Test
  void aHugeSheetNameIsCutOnceAndDoesNotMultiplyAcrossParts() {
    var rows = new ArrayList<Row>();
    rows.add(row(1, "Name"));
    for (int i = 2; i < 400; i++) {
      rows.add(row(i, "v" + i));
    }
    String name = "N".repeat(100_000);
    var parts = render(name, rows, ReadLimits.standard().withRowsPerPart(1));
    assertThat(parts).hasSizeGreaterThan(300);
    assertThat(parts).allSatisfy(p -> {
      assertThat(p.label().length()).isLessThan(230);
      assertThat((String) p.locator().get("sheet")).hasSize(200);
    });
  }
}
