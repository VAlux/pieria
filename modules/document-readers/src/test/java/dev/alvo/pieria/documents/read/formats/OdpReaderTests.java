package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OdpReaderTests extends DocumentReaderContractTests {

  private static String frame(String cls, String... paragraphs) {
    String attr = cls == null ? "" : " presentation:class=\"" + cls + "\"";
    return "<draw:frame" + attr + "><draw:text-box>"
        + String.join("", Arrays.stream(paragraphs).map(p -> "<text:p>" + p + "</text:p>").toList())
        + "</draw:text-box></draw:frame>";
  }

  private static String page(String name, String attrs, String... inner) {
    return "<draw:page draw:name=\"" + name + "\" " + attrs + ">" + String.join("", inner) + "</draw:page>";
  }

  private static byte[] odp(String styles, String... pages) {
    return Fixtures.odf(
        Fixtures.ODP_MIME,
        Fixtures.odfContent(styles, "<office:presentation>" + String.join("", pages) + "</office:presentation>"),
        null);
  }

  private ReadDocument read(byte[] bytes) {
    return reader().read(new ReadInput(bytes, "a.odp", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new OdpReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.odp", odp("", page("Roadmap", "", frame("title", "Hello"), frame(null, "World")))));
  }

  @Override
  protected List<byte[]> malformed() {
    byte[] good = odp("", page("Roadmap", "", frame(null, "Some text long enough to truncate the zip")));
    return List.of(
        Arrays.copyOf(good, good.length / 2),
        "not a zip".getBytes(),
        Fixtures.odf(Fixtures.ODP_MIME, "<office:document-content><office:body><draw:page>", null),
        Fixtures.zip(new LinkedHashMap<>(Map.of("mimetype", Fixtures.ODP_MIME))));
  }

  @Test
  void pageNameLabelsTheSlide() {
    var doc = read(odp("", page("Roadmap", "", frame(null, "Q1", "Q2"))));
    ReadPart part = doc.parts().get(0);
    assertThat(part.label()).isEqualTo("slide 1 — Roadmap");
    assertThat(part.locator()).containsEntry("slide", 1).containsEntry("title", "Roadmap");
    assertThat(part.text()).isEqualTo("Q1\nQ2");
  }

  @Test
  void titleFrameWinsOverADefaultPageName() {
    var doc = read(odp("", page("page1", "", frame("title", "Budget"), frame("outline", "Item"))));
    assertThat(doc.parts().get(0).label()).isEqualTo("slide 1 — Budget");
    assertThat(doc.parts().get(0).text()).isEqualTo("Budget\n\nItem");
  }

  @Test
  void titleFrameWinsOverANonDefaultPageName() {
    var doc = read(odp("", page("Roadmap", "", frame("title", "Budget"), frame(null, "Item"))));
    assertThat(doc.parts().get(0).label()).isEqualTo("slide 1 — Budget");
  }

  @Test
  void defaultPageNameIsNotATitle() {
    var doc = read(odp("", page("page1", "", frame(null, "Just text"))));
    assertThat(doc.parts().get(0).label()).isEqualTo("slide 1");
    assertThat(doc.parts().get(0).locator()).doesNotContainKey("title");
  }

  @Test
  void notesAppended() {
    String notes =
        "<presentation:notes>"
            + "<draw:frame presentation:class=\"page\"><draw:image/></draw:frame>"
            + frame("notes", "Say hello")
            + frame("page-number", "7")
            + "</presentation:notes>";
    var doc = read(odp("", page("Intro", "", frame(null, "Hi"), notes)));
    assertThat(doc.parts().get(0).text()).isEqualTo("Hi\n\nNotes:\nSay hello");
  }

  @Test
  void hiddenSlidesSkippedButNumberingKept() {
    String styles =
        "<style:style style:name=\"dp2\" style:family=\"drawing-page\"><style:drawing-page-properties presentation:visibility=\"hidden\"/></style:style>";
    var doc =
        read(
            odp(
                styles,
                page("one", "", frame(null, "a")),
                page("two", "draw:style-name=\"dp2\"", frame(null, "b")),
                page("three", "", frame(null, "c"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("slide 1 — one", "slide 3 — three");
  }

  @Test
  void tableCellsAsPipeRows() {
    String table =
        "<draw:frame><table:table>"
            + "<table:table-row><table:table-cell><text:p>Name</text:p></table:table-cell><table:table-cell><text:p>Qty</text:p></table:table-cell></table:table-row>"
            + "<table:table-row><table:table-cell><text:p>Pens</text:p></table:table-cell><table:table-cell><text:p>4</text:p></table:table-cell></table:table-row>"
            + "</table:table></draw:frame>";
    var doc = read(odp("", page("t", "", table)));
    assertThat(doc.parts().get(0).text()).isEqualTo("Name | Qty\nPens | 4");
  }

  @Test
  void slideWithNoTextYieldsNoPart() {
    var doc = read(odp("", page("empty", ""), page("full", "", frame(null, "kept"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("slide 2 — full");
  }

  @Test
  void longSlideSplitsIntoPartsWithTheSameLocator() {
    String line = "word ".repeat(60).strip();
    String[] many = new String[60];
    Arrays.fill(many, line);
    var doc = read(odp("", page("Big", "", frame(null, many))));
    assertThat(doc.parts()).hasSizeGreaterThan(1);
    assertThat(doc.parts()).allSatisfy(p -> {
      assertThat(p.label()).isEqualTo("slide 1 — Big");
      assertThat(p.locator()).isEqualTo(doc.parts().get(0).locator());
    });
    assertThat(String.join("", doc.parts().stream().map(ReadPart::text).toList()).replaceAll("\\s", ""))
        .hasSize(line.replace(" ", "").repeat(60).length());
  }
}
