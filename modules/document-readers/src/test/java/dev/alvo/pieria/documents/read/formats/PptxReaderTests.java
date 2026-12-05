package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.Fixtures.Slide;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PptxReaderTests extends DocumentReaderContractTests {

  private static String slide(String attrs, String... shapes) {
    return "<p:sld xmlns:p=\"" + Fixtures.P_NS + "\" xmlns:a=\"" + Fixtures.A_NS + "\" " + attrs
        + "><p:cSld><p:spTree>" + String.join("", shapes) + "</p:spTree></p:cSld></p:sld>";
  }

  private static String paras(String... texts) {
    return "<p:txBody>"
        + String.join("", Arrays.stream(texts).map(t -> "<a:p><a:r><a:t>" + t + "</a:t></a:r></a:p>").toList())
        + "</p:txBody>";
  }

  private static String shape(String phType, String... texts) {
    String ph = phType == null ? "" : "<p:ph type=\"" + phType + "\"/>";
    return "<p:sp><p:nvSpPr><p:cNvPr id=\"1\" name=\"s\"/><p:cNvSpPr/><p:nvPr>" + ph + "</p:nvPr></p:nvSpPr>"
        + paras(texts) + "</p:sp>";
  }

  private static String table(String[]... rows) {
    var xml = new StringBuilder("<p:graphicFrame><a:graphic><a:graphicData><a:tbl>");
    for (String[] row : rows) {
      xml.append("<a:tr>");
      for (String cell : row) {
        xml.append("<a:tc><a:txBody><a:p><a:r><a:t>").append(cell).append("</a:t></a:r></a:p></a:txBody></a:tc>");
      }
      xml.append("</a:tr>");
    }
    return xml.append("</a:tbl></a:graphicData></a:graphic></p:graphicFrame>").toString();
  }

  private ReadDocument read(byte[] bytes) {
    return reader().read(new ReadInput(bytes, "a.pptx", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new PptxReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(
        new Fixture("a.pptx", Fixtures.pptx(slide("", shape("title", "Hello"), shape(null, "World")))),
        new Fixture(
            "a.pptm",
            Fixtures.pptx(
                List.of(new Slide("slide1.xml", slide("", shape(null, "Macro")), null)), Fixtures.PPTM_MAIN)));
  }

  @Override
  protected List<byte[]> malformed() {
    byte[] good = Fixtures.pptx(slide("", shape(null, "Some text long enough to truncate the zip")));
    return List.of(
        Arrays.copyOf(good, good.length / 2),
        "not a zip".getBytes(),
        Fixtures.pptx("<p:sld><p:cSld>"),
        Fixtures.zip(new LinkedHashMap<>(Map.of("other.xml", "<a/>"))));
  }

  @Test
  void slideOrderFromPresentationXml() {
    var doc =
        read(
            Fixtures.pptx(
                List.of(
                    new Slide("slide2.xml", slide("", shape("title", "B")), null),
                    new Slide("slide1.xml", slide("", shape("title", "A")), null)),
                Fixtures.PPTX_MAIN));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("slide 1 — B", "slide 2 — A");
  }

  @Test
  void titleFromTitlePlaceholder() {
    var doc = read(Fixtures.pptx(slide("", shape("ctrTitle", "Roadmap"), shape(null, "Q1", "Q2"))));
    ReadPart part = doc.parts().get(0);
    assertThat(part.locator()).containsEntry("slide", 1).containsEntry("title", "Roadmap");
    assertThat(part.label()).isEqualTo("slide 1 — Roadmap");
    assertThat(part.text()).isEqualTo("Roadmap\n\nQ1\nQ2");
  }

  @Test
  void slideWithoutTitleHasNoTitleKey() {
    var doc = read(Fixtures.pptx(slide("", shape(null, "Just text"))));
    assertThat(doc.parts().get(0).locator()).containsEntry("slide", 1).doesNotContainKey("title");
    assertThat(doc.parts().get(0).label()).isEqualTo("slide 1");
  }

  @Test
  void notesAppended() {
    String notes =
        slide("", shape("sldImg"), shape("body", "Say hello"), shape("sldNum", "7"), shape("dt", "May 1"));
    var doc =
        read(
            Fixtures.pptx(
                List.of(new Slide("slide1.xml", slide("", shape(null, "Hi")), notes)), Fixtures.PPTX_MAIN));
    assertThat(doc.parts().get(0).text()).isEqualTo("Hi\n\nNotes:\nSay hello");
  }

  @Test
  void hiddenSlidesSkippedButNumberingKept() {
    var doc =
        read(
            Fixtures.pptx(
                slide("", shape(null, "one")), slide("show=\"0\"", shape(null, "two")), slide("", shape(null, "three"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("slide 1", "slide 3");
  }

  @Test
  void tableCellsAsPipeRows() {
    var doc = read(Fixtures.pptx(slide("", table(new String[] {"Name", "Qty"}, new String[] {"Pens", "4"}))));
    assertThat(doc.parts().get(0).text()).isEqualTo("Name | Qty\nPens | 4");
  }

  @Test
  void slideWithNoTextYieldsNoPart() {
    var doc = read(Fixtures.pptx(slide("", shape(null)), slide("", shape(null, "kept"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("slide 2");
  }

  @Test
  void longSlideSplitsIntoPartsWithTheSameLocator() {
    String line = "word ".repeat(60).strip();
    String[] many = new String[60];
    Arrays.fill(many, line);
    var doc = read(Fixtures.pptx(slide("", shape("title", "Big"), shape(null, many))));
    assertThat(doc.parts()).hasSizeGreaterThan(1);
    assertThat(doc.parts()).allSatisfy(p -> {
      assertThat(p.label()).isEqualTo("slide 1 — Big");
      assertThat(p.locator()).isEqualTo(doc.parts().get(0).locator());
      assertThat(p.text().length()).isLessThanOrEqualTo(ReadLimits.standard().maxPartChars());
    });
    assertThat(String.join("", doc.parts().stream().map(ReadPart::text).toList()).replaceAll("\\s", ""))
        .hasSize(("Big" + line.replace(" ", "").repeat(60)).length());
  }
}
