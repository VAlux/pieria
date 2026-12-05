package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OdtReaderTests extends DocumentReaderContractTests {

  private static byte[] odt(String body) {
    return Fixtures.odf(Fixtures.ODT_MIME, Fixtures.odfContent("", "<office:text>" + body + "</office:text>"), null);
  }

  private ReadDocument read(byte[] bytes) {
    return reader().read(new ReadInput(bytes, "a.odt", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new OdtReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.odt", odt("<text:h text:outline-level=\"1\">Hi</text:h><text:p>World</text:p>")));
  }

  @Override
  protected List<byte[]> malformed() {
    byte[] good = odt("<text:p>Some text long enough to truncate the zip</text:p>");
    return List.of(
        Arrays.copyOf(good, good.length / 2),
        "not a zip".getBytes(),
        Fixtures.odf(Fixtures.ODT_MIME, "<office:document-content><office:body>", null),
        Fixtures.zip(new LinkedHashMap<>(Map.of("mimetype", Fixtures.ODT_MIME))));
  }

  @Test
  void headingStartsASectionAndEarlierTextIsBeginning() {
    var doc =
        read(
            odt(
                "<text:p>Intro</text:p><text:h text:outline-level=\"2\">Plan</text:h>"
                    + "<text:p>Do it</text:p>"));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("beginning", "section Plan");
    assertThat(doc.parts().get(1).text()).isEqualTo("## Plan\n\nDo it");
  }

  @Test
  void spacesAndLineBreaksAreHonoured() {
    var doc = read(odt("<text:p>a<text:s text:c=\"3\"/>b<text:line-break/>c<text:tab/>d</text:p>"));
    assertThat(doc.parts().get(0).text()).isEqualTo("a   b\nc d");
  }

  @Test
  void spansAndWhitespaceCollapse() {
    var doc = read(odt("<text:p>one   <text:span>two\n   three</text:span></text:p>"));
    assertThat(doc.parts().get(0).text()).isEqualTo("one two three");
  }

  @Test
  void tablesAsPipeRows() {
    var doc =
        read(
            odt(
                "<table:table><table:table-row><table:table-cell><text:p>Name</text:p></table:table-cell>"
                    + "<table:table-cell><text:p>Qty</text:p></table:table-cell></table:table-row>"
                    + "<table:table-row><table:table-cell><text:p>Pens</text:p></table:table-cell>"
                    + "<table:table-cell><text:p>4</text:p></table:table-cell></table:table-row></table:table>"));
    assertThat(doc.parts().get(0).text()).isEqualTo("Name | Qty\nPens | 4");
  }

  @Test
  void bodyLinesThatLookLikeHeadingsDoNotSplit() {
    var doc = read(odt("<text:p>intro</text:p><text:p># not a heading</text:p>"));
    assertThat(doc.parts()).hasSize(1);
    assertThat(doc.parts().get(0).text()).isEqualTo("intro\n\n\\# not a heading");
  }

  @Test
  void commentsAreLeftOut() {
    var doc =
        read(
            odt(
                "<text:p>Body<office:annotation><text:p>secret note</text:p></office:annotation></text:p>"));
    assertThat(doc.parts().get(0).text()).isEqualTo("Body");
  }

  @Test
  void titleAndDateFromMeta() {
    byte[] bytes =
        Fixtures.odf(
            Fixtures.ODT_MIME,
            Fixtures.odfContent("", "<office:text><text:p>x</text:p></office:text>"),
            Fixtures.odfMeta("Quarterly plan", "2026-12-04T10:30:00"));
    var doc = read(bytes);
    assertThat(doc.title()).isEqualTo("Quarterly plan");
    assertThat(doc.date()).isEqualTo(Instant.parse("2026-12-04T10:30:00Z"));
  }

  @Test
  void dateWithOffsetIsConverted() {
    byte[] bytes =
        Fixtures.odf(
            Fixtures.ODT_MIME,
            Fixtures.odfContent("", "<office:text><text:p>x</text:p></office:text>"),
            Fixtures.odfMeta(null, "2026-12-04T10:30:00+02:00"));
    assertThat(read(bytes).date()).isEqualTo(Instant.parse("2026-12-04T08:30:00Z"));
  }

  @Test
  void longSectionSplitsAndKeepsEverything() {
    String line = "word ".repeat(60).strip();
    String paragraphs = ("<text:p>" + line + "</text:p>").repeat(40);
    var doc = read(odt("<text:h text:outline-level=\"1\">Big</text:h>" + paragraphs));
    assertThat(doc.parts()).hasSizeGreaterThan(1);
    assertThat(doc.parts()).allSatisfy(p -> assertThat(p.text().length()).isLessThanOrEqualTo(7_000));
    assertThat(String.join("", doc.parts().stream().map(ReadPart::text).toList()).replaceAll("\\s", ""))
        .hasSize(("#Big" + line.replace(" ", "").repeat(40)).length());
  }

  @Test
  void manySpaceElementsAreBoundedInTimeAndOutput() {
    String paragraph = "<text:p>" + "x<text:s text:c=\"1000\"/>".repeat(100_000) + "</text:p>";
    long start = System.nanoTime();
    var doc = read(odt(paragraph));
    assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(5_000);
    // 100k elements, each padded by at most 16 spaces
    assertThat(doc.parts().stream().mapToInt(p -> p.text().length()).sum()).isLessThan(5_000_000);
  }

  @Test
  void consecutiveSpaceElementsCollapse() {
    var doc = read(odt("<text:p>a<text:s text:c=\"3\"/><text:s text:c=\"3\"/>b</text:p>"));
    assertThat(doc.parts().get(0).text()).isEqualTo("a   b");
  }
}
