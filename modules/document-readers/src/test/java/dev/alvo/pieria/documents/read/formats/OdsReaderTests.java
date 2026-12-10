package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OdsReaderTests extends DocumentReaderContractTests {

  private static String str(String text) {
    return "<table:table-cell office:value-type=\"string\"><text:p>" + text + "</text:p></table:table-cell>";
  }

  private static String num(String value) {
    return "<table:table-cell office:value-type=\"float\" office:value=\"" + value + "\"><text:p>shown</text:p></table:table-cell>";
  }

  private static String row(String... cells) {
    return "<table:table-row>" + String.join("", cells) + "</table:table-row>";
  }

  private static String sheet(String name, String... rows) {
    return "<table:table table:name=\"" + name + "\">" + String.join("", rows) + "</table:table>";
  }

  private static byte[] ods(String styles, String... sheets) {
    return Fixtures.odf(
        Fixtures.ODS_MIME,
        Fixtures.odfContent(styles, "<office:spreadsheet>" + String.join("", sheets) + "</office:spreadsheet>"),
        null);
  }

  private ReadDocument read(byte[] bytes) {
    return reader().read(new ReadInput(bytes, "a.ods", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new OdsReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.ods", ods("", sheet("Q3", row(str("Item"), str("Qty")), row(str("Pens"), num("4"))))));
  }

  @Override
  protected List<byte[]> malformed() {
    byte[] good = ods("", sheet("Q3", row(str("Item"), str("Qty")), row(str("Pens"), num("4"))));
    return List.of(
        Arrays.copyOf(good, good.length / 2),
        "not a zip".getBytes(),
        Fixtures.odf(Fixtures.ODS_MIME, "<office:document-content><office:body><table:table>", null),
        Fixtures.zip(new LinkedHashMap<>(Map.of("mimetype", Fixtures.ODS_MIME))));
  }

  @Test
  void sheetBecomesOverviewAndRows() {
    var doc = read(ods("", sheet("Q3", row(str("Item"), str("Qty")), row(str("Pens"), num("4")))));
    assertThat(doc.parts()).extracting(ReadPart::label).contains("sheet Q3, overview");
    assertThat(doc.parts().stream().map(ReadPart::text).reduce("", String::concat)).contains("Pens").contains("4");
  }

  @Test
  void repeatedEmptyRowsAreSkipped() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("A"), str("B")),
                    "<table:table-row table:number-rows-repeated=\"3\"><table:table-cell table:number-columns-repeated=\"16384\"/></table:table-row>",
                    row(str("x"), str("y")),
                    "<table:table-row table:number-rows-repeated=\"1048576\"><table:table-cell table:number-columns-repeated=\"1024\"/></table:table-row>")));
    String all = doc.parts().stream().map(ReadPart::text).reduce("", String::concat);
    assertThat(all).contains("x").contains("y");
    assertThat(doc.parts().stream().map(ReadPart::label).toList()).anyMatch(l -> l.contains("rows 5"));
  }

  @Test
  void repeatedValueRunCapped() {
    byte[] bytes =
        ods(
            "",
            sheet(
                "S",
                row(
                    "<table:table-cell table:number-columns-repeated=\"5000\" office:value-type=\"float\" office:value=\"1\"/>")));
    assertThatThrownBy(() -> read(bytes)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void repeatedValueRowsCapped() {
    byte[] bytes =
        ods(
            "",
            sheet(
                "S",
                "<table:table-row table:number-rows-repeated=\"5000\">" + num("1") + "</table:table-row>"));
    assertThatThrownBy(() -> read(bytes)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void repeatedValuesWithinTheCapExpand() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("A"), str("B"), str("C")),
                    "<table:table-row table:number-rows-repeated=\"3\">" + str("z") + "</table:table-row>")));
    String all = doc.parts().stream().map(ReadPart::text).reduce("", String::concat);
    assertThat(all.split("z", -1).length - 1).isGreaterThanOrEqualTo(3);
  }

  @Test
  void trailingRepeatedEmptyCellsAreNotMaterialised() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("A"), str("B"), "<table:table-cell table:number-columns-repeated=\"1000000\"/>"),
                    row(str("1"), str("2"), "<table:table-cell table:number-columns-repeated=\"1000000\"/>"))));
    var overview = doc.parts().get(0).text();
    assertThat(overview).contains("Columns: A, B").doesNotContain("Column C");
  }

  @Test
  void dateValueUsedForDates() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("When"), str("What")),
                    row(
                        "<table:table-cell office:value-type=\"date\" office:date-value=\"2026-12-10\"><text:p>12/10/26</text:p></table:table-cell>",
                        str("launch")))));
    String all = doc.parts().stream().map(ReadPart::text).reduce("", String::concat);
    assertThat(all).contains("2026-12-10").doesNotContain("12/10/26");
  }

  @Test
  void dateTimeKeepsTimeOfDay() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("When")),
                    row("<table:table-cell office:value-type=\"date\" office:date-value=\"2026-12-10T14:30:00\"/>"))));
    assertThat(doc.parts().stream().map(ReadPart::text).reduce("", String::concat)).contains("2026-12-10T14:30");
  }

  @Test
  void numbersUseOfficeValueAndBooleansAreUppercase() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("N"), str("B")),
                    row(
                        "<table:table-cell office:value-type=\"float\" office:value=\"0.1\"><text:p>10 %</text:p></table:table-cell>",
                        "<table:table-cell office:value-type=\"boolean\" office:boolean-value=\"true\"><text:p>x</text:p></table:table-cell>"))));
    String all = doc.parts().stream().map(ReadPart::text).reduce("", String::concat);
    assertThat(all).contains("0.1").contains("TRUE").doesNotContain("10 %");
  }

  @Test
  void hiddenSheetSkipped() {
    String styles =
        "<style:style style:name=\"ta2\" style:family=\"table\"><style:table-properties table:display=\"false\"/></style:style>";
    var doc =
        reader()
            .read(
                new ReadInput(
                    ods(
                        styles,
                        sheet("Visible", row(str("A")), row(str("1"))),
                        "<table:table table:name=\"Secret\" table:style-name=\"ta2\">"
                            + row(str("hidden")) + row(str("data")) + "</table:table>"),
                    "a.ods",
                    null,
                    ReadLimits.standard()));
    assertThat(doc.parts()).isNotEmpty();
    assertThat(doc.parts()).extracting(ReadPart::label).noneMatch(l -> l.contains("Secret"));
  }

  @Test
  void multiLineCellJoinsParagraphs() {
    var doc =
        read(
            ods(
                "",
                sheet(
                    "S",
                    row(str("Note")),
                    row("<table:table-cell office:value-type=\"string\"><text:p>one</text:p><text:p>two</text:p></table:table-cell>"))));
    assertThat(doc.parts().stream().map(ReadPart::text).reduce("", String::concat)).contains("one\ntwo");
  }

  @Test
  void aValueFarToTheRightIsRefusedNotPadded() {
    byte[] bytes =
        ods(
            "",
            sheet(
                "S",
                row(
                    str("A"),
                    "<table:table-cell table:number-columns-repeated=\"1048000\"/>",
                    str("far"))));
    assertThatThrownBy(() -> read(bytes)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void aFarEmptyRunWithNoValueAfterItStaysSmall() {
    String one =
        sheet("S", row(str("A"), "<table:table-cell table:number-columns-repeated=\"1048000\"/>"));
    var doc = read(ods("", one, one.replace("\"S\"", "\"T\""), one.replace("\"S\"", "\"U\"")));
    assertThat(doc.parts()).hasSize(3);
    assertThat(doc.parts()).allSatisfy(p -> assertThat(p.text().length()).isLessThan(200));
  }

  @Test
  void hugeRepeatCountsDoNotOverflow() {
    String big = "9223372036854775807";
    byte[] columns =
        ods(
            "",
            sheet(
                "S",
                row(
                    "<table:table-cell table:number-columns-repeated=\"" + big + "\"/>",
                    "<table:table-cell table:number-columns-repeated=\"" + big + "\"/>",
                    str("x"))));
    byte[] rows =
        ods(
            "",
            sheet(
                "S",
                "<table:table-row table:number-rows-repeated=\"" + big + "\"><table:table-cell/></table:table-row>",
                "<table:table-row table:number-rows-repeated=\"" + big + "\"><table:table-cell/></table:table-row>",
                row(str("x"))));
    assertThatThrownBy(() -> read(columns)).isInstanceOf(UnreadableDocumentException.class);
    assertThat(read(rows).parts()).isNotEmpty();
  }

  @Test
  void malformedRepeatAttributesAreUnreadable() {
    byte[] bytes =
        ods(
            "",
            sheet("S", "<table:table-row table:number-rows-repeated=\"lots\">" + str("x") + "</table:table-row>"));
    assertThatThrownBy(() -> read(bytes)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void manySpaceElementsInACellAreBounded() {
    String cell =
        "<table:table-cell office:value-type=\"string\"><text:p>"
            + "x<text:s text:c=\"1000\"/>".repeat(50_000)
            + "</text:p></table:table-cell>";
    long start = System.nanoTime();
    var doc = read(ods("", sheet("S", row(str("H")), row(cell))));
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000);
    assertThat(doc.parts().stream().mapToInt(p -> p.text().length()).sum()).isLessThan(5_000_000);
  }
}
