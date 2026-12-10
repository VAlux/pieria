package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocxReaderTests extends DocumentReaderContractTests {

  private static String body(String... blocks) {
    return "<w:document xmlns:w=\""
        + Fixtures.W_NS
        + "\"><w:body>"
        + String.join("", blocks)
        + "</w:body></w:document>";
  }

  private static String p(String text) {
    return "<w:p><w:r><w:t>" + text + "</w:t></w:r></w:p>";
  }

  private static String h(String styleId, String text) {
    return "<w:p><w:pPr><w:pStyle w:val=\""
        + styleId
        + "\"/></w:pPr><w:r><w:t>"
        + text
        + "</w:t></w:r></w:p>";
  }

  private static String cell(String text) {
    return "<w:tc>" + p(text) + "</w:tc>";
  }

  private static String row(String... cells) {
    return "<w:tr>" + String.join("", java.util.Arrays.stream(cells).map(DocxReaderTests::cell).toList()) + "</w:tr>";
  }

  private ReadDocument read(byte[] bytes) {
    return reader().read(new ReadInput(bytes, "a.docx", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new DocxReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(
        new Fixture("a.docx", Fixtures.docx(body(p("Intro"), h("Heading1", "Pricing"), p("Ten")))));
  }

  @Override
  protected List<byte[]> malformed() {
    byte[] good = Fixtures.docx(body(p("Intro text that is long enough to truncate")));
    return List.of(
        java.util.Arrays.copyOf(good, good.length / 2),
        "not a zip".getBytes(),
        Fixtures.docx("<w:document><w:body><w:p>"),
        Fixtures.zip(new java.util.LinkedHashMap<>(java.util.Map.of("other.xml", "<a/>"))));
  }

  @Test
  void headingsStartSections() {
    var doc = read(Fixtures.docx(body(p("Intro text"), h("Heading1", "Pricing"), p("Ten euros"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("beginning", "section Pricing");
    assertThat(doc.parts().get(0).text()).isEqualTo("Intro text");
    assertThat(doc.parts().get(1).text()).isEqualTo("# Pricing\n\nTen euros");
    assertThat(doc.parts().get(1).locator()).containsEntry("section", "Pricing");
  }

  @Test
  void localizedHeadingStyleResolvedThroughStylesXml() {
    String styles =
        "<w:styles xmlns:w=\""
            + Fixtures.W_NS
            + "\"><w:style w:type=\"paragraph\" w:styleId=\"berschrift1\">"
            + "<w:name w:val=\"heading 1\"/></w:style>"
            + "<w:style w:type=\"paragraph\" w:styleId=\"Titel\"><w:name w:val=\"Title\"/></w:style></w:styles>";
    var doc =
        read(Fixtures.docx(body(h("Titel", "Handbook"), h("berschrift1", "Preise"), p("Zehn")), styles));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("section Handbook", "section Preise");
    assertThat(doc.parts().get(1).text()).isEqualTo("# Preise\n\nZehn");
  }

  @Test
  void everyHeadingLevelStartsASection() {
    var doc = read(Fixtures.docx(body(h("Heading1", "A"), h("Heading3", "Deep"), p("x"), h("Heading6", "Six"), p("y"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("section A", "section Deep", "section Six");
    assertThat(doc.parts().get(1).text()).isEqualTo("### Deep\n\nx");
  }

  @Test
  void fakeHeadingsInTablesAndAfterBreaksDoNotSplit() {
    String broken = "<w:p><w:r><w:t>text</w:t><w:br/><w:t>## Also fake</w:t></w:r></w:p>";
    var doc =
        read(Fixtures.docx(body(broken, "<w:tbl>" + row("# Fake", "b") + "</w:tbl>")));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("beginning");
    assertThat(doc.parts().get(0).text()).contains("\\## Also fake").contains("\\# Fake | b");
  }

  @Test
  void alternateContentTextAppearsOnce() {
    String mc = "http://schemas.openxmlformats.org/markup-compatibility/2006";
    String alt =
        "<w:p><mc:AlternateContent xmlns:mc=\"" + mc + "\"><mc:Choice Requires=\"x\"><w:r><w:t>once</w:t></w:r></mc:Choice>"
            + "<mc:Fallback><w:r><w:t>once</w:t></w:r></mc:Fallback></mc:AlternateContent></w:p>";
    assertThat(read(Fixtures.docx(body(alt))).parts().get(0).text()).isEqualTo("once");
  }

  @Test
  void tablesRenderAsPipeRows() {
    var doc =
        read(Fixtures.docx(body("<w:tbl>" + row("a", "b") + row("c", "d") + "</w:tbl>")));
    assertThat(doc.parts().get(0).text()).isEqualTo("a | b\nc | d");
  }

  @Test
  void tabsAndBreaks() {
    String para = "<w:p><w:r><w:t>one</w:t><w:tab/><w:t>two</w:t><w:br/><w:t>three</w:t></w:r></w:p>";
    assertThat(read(Fixtures.docx(body(para))).parts().get(0).text()).isEqualTo("one two\nthree");
  }

  @Test
  void titleAndModifiedFromCoreProperties() {
    var doc =
        read(Fixtures.docxWithCore(body(p("x")), "Q3 plan", "2026-11-02T10:11:12Z"));
    assertThat(doc.title()).isEqualTo("Q3 plan");
    assertThat(doc.date()).isEqualTo(Instant.parse("2026-11-02T10:11:12Z"));
  }

  @Test
  void macroEnabledContentTypeRecognized() {
    byte[] docm = Fixtures.docm(body(p("x")));
    assertThat(reader().recognizes(Probe.of(docm, "a.docm", ReadLimits.standard()))).isTrue();
    assertThat(read(docm).parts()).hasSize(1);
    assertThat(reader().format().extensions()).containsExactly("docx", "docm");
    assertThat(reader().signatureOnly()).isTrue();
  }

  @Test
  void aBodyParagraphThatLooksLikeAHeadingDoesNotStartASection() {
    var doc = read(Fixtures.docx(body(p("# not a heading"), p("more"))));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("beginning");
  }

  @Test
  void aVeryLongSectionIsSplitNotTruncated() {
    String para = "word ".repeat(300).strip();
    String[] blocks = new String[9];
    blocks[0] = h("Heading1", "Big");
    for (int i = 1; i < 9; i++) {
      blocks[i] = p(para + i);
    }
    var doc = read(Fixtures.docx(body(blocks)));
    assertThat(doc.parts().size()).isGreaterThan(1);
    assertThat(doc.parts().get(1).label()).isEqualTo("section Big, part 2");
    String all = String.join("\n", doc.parts().stream().map(ReadPart::text).toList());
    for (int i = 1; i < 9; i++) {
      assertThat(all).contains(para + i);
    }
  }

  @Test
  void textInsideTextBoxesIsKeptOnce() {
    String boxed =
        "<w:p><w:r><w:t>before</w:t></w:r><w:r><w:txbxContent>"
            + p("inside")
            + "</w:txbxContent></w:r></w:p>";
    String text = read(Fixtures.docx(body(boxed))).parts().get(0).text();
    assertThat(text).contains("before").contains("inside");
    assertThat(text.indexOf("inside")).isEqualTo(text.lastIndexOf("inside"));
  }

  @Test
  void aFewKilobytesThatInflateToMillionsOfCharactersAreRefused() {
    String paragraph = p("a".repeat(1_000));
    byte[] bomb = Fixtures.docx(body(Collections.nCopies(3_000, paragraph).toArray(String[]::new)));
    ReadLimits limits = ReadLimits.standard().withExpansion(50, 0);

    assertThat(bomb.length).isLessThan(30_000);
    assertThatThrownBy(
            () -> reader().read(new ReadInput(bomb, "bomb.docx", null, limits)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage(EXPANDS);
  }
}
