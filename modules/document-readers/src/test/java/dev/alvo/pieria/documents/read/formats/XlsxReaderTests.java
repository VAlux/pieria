package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.Fixtures.Sheet;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class XlsxReaderTests extends DocumentReaderContractTests {

  private static String s(String ref, int index) {
    return "<c r=\"" + ref + "\" t=\"s\"><v>" + index + "</v></c>";
  }

  private static String n(String ref, String value) {
    return "<c r=\"" + ref + "\"><v>" + value + "</v></c>";
  }

  private static String h(String ref, String text) {
    return "<c r=\"" + ref + "\" t=\"inlineStr\"><is><t>" + text + "</t></is></c>";
  }

  private static String row(int number, String... cells) {
    return "<row r=\"" + number + "\">" + String.join("", cells) + "</row>";
  }

  private static String strings(String... items) {
    var xml = new StringBuilder("<sst xmlns=\"" + Fixtures.S_NS + "\">");
    for (String item : items) {
      xml.append("<si>").append(item).append("</si>");
    }
    return xml.append("</sst>").toString();
  }

  private static String t(String text) {
    return "<t>" + text + "</t>";
  }

  private ReadDocument read(byte[] bytes) {
    return read(bytes, ReadLimits.standard());
  }

  private ReadDocument read(byte[] bytes, ReadLimits limits) {
    return reader().read(new ReadInput(bytes, "a.xlsx", null, limits));
  }

  private byte[] withStyles(Map<Integer, String> custom, int[] xfs, String rows) {
    return Fixtures.xlsx(
        List.of(new Sheet("S", null, "sheet1.xml", Fixtures.sheetXml(rows))),
        null,
        Fixtures.stylesXml(custom, xfs),
        false,
        Fixtures.XLSX_MAIN);
  }

  @Override
  protected DocumentReader reader() {
    return new XlsxReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(
        new Fixture(
            "a.xlsx",
            Fixtures.xlsx("Q3", row(1, n("A1", "1"), n("B1", "2")) + row(2, n("A2", "3"), n("B2", "4")))));
  }

  @Override
  protected List<byte[]> malformed() {
    byte[] good = Fixtures.xlsx("Q3", row(1, n("A1", "1")) + row(2, n("A2", "2")));
    return List.of(
        java.util.Arrays.copyOf(good, good.length / 2),
        "not a zip".getBytes(),
        Fixtures.xlsx("Q3", "<row r=\"1\"><c r=\"A1\">"),
        Fixtures.zip(new LinkedHashMap<>(Map.of("other.xml", "<a/>"))));
  }

  @Test
  void sharedInlineNumberBooleanAndFormulaCells() {
    String rows =
        row(1, s("A1", 0), s("B1", 1), s("C1", 2), s("D1", 3))
            + row(
                2,
                s("A2", 4),
                n("B2", "3"),
                "<c r=\"C2\" t=\"b\"><v>1</v></c>",
                "<c r=\"D2\"><f>B2*12</f><v>36</v></c>")
            + row(3, "<c r=\"A3\" t=\"inlineStr\"><is><t>Inline</t></is></c>");
    byte[] book =
        Fixtures.xlsx(
            List.of(new Sheet("S", null, "sheet1.xml", Fixtures.sheetXml(rows))),
            strings(t("Name"), t("Qty"), t("Paid"), t("Total"), t("Acme")),
            null,
            false,
            Fixtures.XLSX_MAIN);
    var doc = read(book);
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("sheet S, overview", "sheet S, rows 2–3");
    assertThat(doc.parts().get(1).text())
        .isEqualTo("Row 2 — Name: Acme; Qty: 3; Paid: TRUE; Total: 36\nRow 3 — Name: Inline");
    assertThat(doc.parts().get(1).locator()).containsEntry("sheet", "S").containsEntry("firstRow", 2);
  }

  @Test
  void richTextRunsConcatenateAndPhoneticTextIsSkipped() {
    String rich = "<r>" + t("Hello ") + "</r><r>" + t("world") + "</r><rPh sb=\"0\" eb=\"1\">" + t("ignored") + "</rPh>";
    byte[] book =
        Fixtures.xlsx(
            List.of(new Sheet("S", null, "sheet1.xml", Fixtures.sheetXml(row(1, s("A1", 1)) + row(2, s("A2", 0))))),
            strings(rich, t("Head")),
            null,
            false,
            Fixtures.XLSX_MAIN);
    assertThat(read(book).parts().get(1).text()).isEqualTo("Row 2 — Head: Hello world");
  }

  @Test
  void dateCellsBecomeIsoDates() {
    String rows =
        row(1, "<c r=\"A1\" t=\"inlineStr\"><is><t>When</t></is></c>")
            + row(2, "<c r=\"A2\" s=\"1\"><v>46000</v></c>")
            + row(3, "<c r=\"A3\" s=\"1\"><v>46000.5</v></c>")
            + row(4, "<c r=\"A4\" s=\"0\"><v>46000</v></c>");
    var doc = read(withStyles(Map.of(), new int[] {0, 14}, rows));
    assertThat(doc.parts().get(1).text())
        .isEqualTo("Row 2 — When: 2025-12-09\nRow 3 — When: 2025-12-09T12:00\nRow 4 — When: 46000");
  }

  @Test
  void dateSystem1904() {
    byte[] book =
        Fixtures.xlsx(
            List.of(
                new Sheet(
                    "S",
                    null,
                    "sheet1.xml",
                    Fixtures.sheetXml(
                        row(1, "<c r=\"A1\" t=\"inlineStr\"><is><t>D</t></is></c>")
                            + row(2, "<c r=\"A2\" s=\"1\"><v>0</v></c>")))),
            null,
            Fixtures.stylesXml(Map.of(), 0, 14),
            true,
            Fixtures.XLSX_MAIN);
    assertThat(read(book).parts().get(1).text()).isEqualTo("Row 2 — D: 1904-01-01");
  }

  @Test
  void customDateFormatDetected() {
    String rows =
        row(1, "<c r=\"A1\" t=\"inlineStr\"><is><t>A</t></is></c>", "<c r=\"B1\" t=\"inlineStr\"><is><t>B</t></is></c>")
            + row(2, "<c r=\"A2\" s=\"1\"><v>46000</v></c>", "<c r=\"B2\" s=\"2\"><v>7</v></c>");
    var doc =
        read(withStyles(Map.of(164, "dd/mm/yyyy", 165, "\"d\"0"), new int[] {0, 164, 165}, rows));
    assertThat(doc.parts().get(1).text()).isEqualTo("Row 2 — A: 2025-12-09; B: 7");
  }

  @Test
  void hiddenSheetsSkipped() {
    byte[] book =
        Fixtures.xlsx(
            List.of(
                new Sheet("Shown", null, "sheet1.xml", Fixtures.sheetXml(row(1, n("A1", "1")) + row(2, n("A2", "2")))),
                new Sheet("Secret", "hidden", "sheet2.xml", Fixtures.sheetXml(row(1, n("A1", "9")) + row(2, n("A2", "8")))),
                new Sheet("Deep", "veryHidden", "sheet3.xml", Fixtures.sheetXml(row(1, n("A1", "9"))))),
            null,
            null,
            false,
            Fixtures.XLSX_MAIN);
    assertThat(read(book).parts()).allSatisfy(p -> assertThat(p.locator()).containsEntry("sheet", "Shown"));
  }

  @Test
  void sheetOrderFromWorkbookNotFileNames() {
    byte[] book =
        Fixtures.xlsx(
            List.of(
                new Sheet("First", null, "sheet2.xml", Fixtures.sheetXml(row(1, n("A1", "1")) + row(2, n("A2", "2")))),
                new Sheet("Second", null, "sheet1.xml", Fixtures.sheetXml(row(1, n("A1", "1")) + row(2, n("A2", "2"))))),
            null,
            null,
            false,
            Fixtures.XLSX_MAIN);
    var sheets = read(book).parts().stream().map(p -> p.locator().get("sheet")).distinct().toList();
    assertThat(sheets).containsExactly("First", "Second");
  }

  @Test
  void cellReferencesGiveRowNumbersAndColumns() {
    String rows =
        row(1, h("A1", "Name"), h("C1", "Code"))
            + row(14, n("C14", "30"));
    var doc = read(Fixtures.xlsx("S", rows));
    assertThat(doc.parts().get(1).text()).isEqualTo("Row 14 — Code: 30");
    assertThat(doc.parts().get(1).locator()).containsEntry("firstRow", 14);
  }

  @Test
  void aSparseFarCellDoesNotAllocateAMillionCells() {
    String rows = row(1, h("A1", "Name")) + row(2, h("A2", "x"), n("XFD1048576", "9"));
    var doc = read(Fixtures.xlsx("S", rows));
    assertThat(doc.parts().getLast().text()).contains("Row 2").contains("Column XFD: 9");
  }

  @Test
  void tooManyCellsAreRefusedWhileStreaming() {
    var rows = new StringBuilder();
    for (int i = 1; i <= 30; i++) {
      rows.append(row(i, n("A" + i, "1"), n("B" + i, "2")));
    }
    ReadLimits tight = new ReadLimits(10_000, 100L << 20, 200L << 20, 1_000, 20, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
    assertThatThrownBy(() -> read(Fixtures.xlsx("S", rows.toString()), tight))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @Test
  void macroEnabledWorkbookRecognized() {
    byte[] xlsm =
        Fixtures.xlsx(
            List.of(new Sheet("S", null, "sheet1.xml", Fixtures.sheetXml(row(1, n("A1", "1")) + row(2, n("A2", "2"))))),
            null,
            null,
            false,
            Fixtures.XLSM_MAIN);
    assertThat(reader().recognizes(Probe.of(xlsm, "a.xlsm", ReadLimits.standard()))).isTrue();
    assertThat(reader().format().extensions()).containsExactly("xlsx", "xlsm");
    assertThat(reader().signatureOnly()).isTrue();
  }

  private String numberRow(String value) {
    var doc = read(Fixtures.xlsx("S", row(1, h("A1", "N")) + row(2, n("A2", value))));
    return doc.parts().getLast().text();
  }

  @Test
  void numbersRenderLikeExcelGeneralAndHostileExponentsAreHarmless() {
    assertThat(numberRow("1.50")).isEqualTo("Row 2 — N: 1.5");
    assertThat(numberRow("0.30000000000000004")).isEqualTo("Row 2 — N: 0.3");
    assertThat(numberRow("1.5E+20")).isEqualTo("Row 2 — N: 1.5E+20");
    assertThat(numberRow("1E999999999")).isEqualTo("Row 2 — N: 1E999999999");
    assertThat(numberRow("1E-999999999")).isEqualTo("Row 2 — N: 0");
  }

  @Test
  void aBigSharedStringReferencedManyTimesIsRefused() {
    var rows = new StringBuilder(row(1, h("A1", "Head")));
    for (int i = 2; i <= 200; i++) {
      rows.append(row(i, s("A" + i, 0)));
    }
    byte[] book =
        Fixtures.xlsx(
            List.of(new Sheet("S", null, "sheet1.xml", Fixtures.sheetXml(rows.toString()))),
            strings(t("x".repeat(1000))),
            null,
            false,
            Fixtures.XLSX_MAIN);
    ReadLimits tight = new ReadLimits(10_000, 100L << 20, 50_000, 1_000, 2_000_000L, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
    assertThatThrownBy(() -> read(book, tight))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @Test
  void aFewKilobytesThatInflateToMillionsOfCharactersAreRefused() {
    StringBuilder rows = new StringBuilder(row(1, h("A1", "Header")));
    for (int i = 2; i < 3_000; i++) {
      rows.append(row(i, h("A" + i, "a".repeat(1_000))));
    }
    byte[] bomb = Fixtures.xlsx("S", rows.toString());
    ReadLimits limits = ReadLimits.standard().withExpansion(50, 0);

    assertThat(bomb.length).isLessThan(60_000);
    assertThatThrownBy(() -> read(bomb, limits))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(EXPANDS);
  }
}
