package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HtmlReaderTests extends DocumentReaderContractTests {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static ReadDocument read(byte[] bytes) {
    return new HtmlReader().read(new ReadInput(bytes, "a.html", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new HtmlReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(
        new Fixture(
            "a.html",
            utf8(
                "<!DOCTYPE html><html><head><title>T</title></head><body><h1>One</h1><p>text</p></body></html>")));
  }

  @Override
  protected List<byte[]> malformed() {
    return List.of(new byte[] {'<', 'h', 't', 'm', 'l', '>', 0, 1});
  }

  @Test
  void headingsBecomeSectionsAndTitleComesFromTheTitleElement() {
    ReadDocument doc =
        read(
            utf8(
                "<html><head><title> My  Page </title></head><body><p>intro</p>"
                    + "<h1>Setup</h1><p>steps</p><h2>Deep</h2><p>more</p></body></html>"));
    assertThat(doc.title()).isEqualTo("My Page");
    assertThat(doc.date()).isNull();
    assertThat(doc.parts())
        .extracting(ReadPart::label)
        .containsExactly("beginning", "section Setup", "section Deep");
    assertThat(doc.parts().get(2).locator()).containsEntry("section", "Deep");
  }

  @Test
  void scriptsAndStylesAreAbsent() {
    ReadDocument doc =
        read(
            utf8(
                "<html><head><style>p{color:red}</style></head><body><script>alert('x')</script>"
                    + "<p>visible</p></body></html>"));
    String all = String.join("\n", doc.parts().stream().map(ReadPart::text).toList());
    assertThat(all).contains("visible").doesNotContain("alert").doesNotContain("color");
  }

  @Test
  void metaCharsetWindows1252IsHonoured() {
    byte[] bytes =
        ("<html><head><meta charset=\"windows-1252\"><title>t</title></head><body><p>café “q”</p></body></html>")
            .getBytes(java.nio.charset.Charset.forName("windows-1252"));
    assertThat(read(bytes).parts().get(0).text()).contains("café “q”");
  }

  @Test
  void httpEquivCharsetIsHonoured() {
    byte[] bytes =
        ("<html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=ISO-8859-1\"></head>"
                + "<body><p>naïve</p></body></html>")
            .getBytes(StandardCharsets.ISO_8859_1);
    assertThat(read(bytes).parts().get(0).text()).contains("naïve");
  }

  @Test
  void utf16WithABomIsDecoded() {
    byte[] bytes = "<html><head><title>t</title></head><body><p>hello é</p></body></html>"
        .getBytes(StandardCharsets.UTF_16);
    assertThat(reader().recognizes(Probe.of(bytes, null, ReadLimits.standard()))).isTrue();
    assertThat(read(bytes).parts().get(0).text()).contains("hello é");
  }

  @Test
  void recognizesDoctypeHtmlOrHeadAndRefusesOthers() {
    assertThat(recognizes("﻿ \n<!DOCTYPE HTML><p>x</p>")).isTrue();
    assertThat(recognizes("<HTML><body>x</body></HTML>")).isTrue();
    assertThat(recognizes("<!-- c --><head><title>x</title></head>")).isTrue();
    assertThat(recognizes("just some prose, not markup")).isFalse();
    assertThat(recognizes("<p>a fragment</p>")).isFalse();
    assertThat(recognizes("%PDF-1.4 <html>")).isFalse();
    assertThat(recognizes("PK\u0003\u0004<html>")).isFalse();
    assertThat(reader().signatureOnly()).isFalse();
  }

  @Test
  void headingLookingBodyTextDoesNotSplitSections() {
    ReadDocument doc =
        read(
            utf8(
                "<html><body><h1>Real</h1><p># not a heading</p><pre># shell comment\necho hi</pre>"
                    + "<p>tail</p></body></html>"));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("section Real");
    assertThat(doc.parts().get(0).text()).contains("# shell comment").contains("not a heading");
  }

  @Test
  void aLongSectionIsSplitNotTruncated() {
    String para = "<p>" + "word ".repeat(400) + "</p>";
    ReadDocument doc = read(utf8("<html><body><h1>Big</h1>" + para.repeat(10) + "</body></html>"));
    assertThat(doc.parts()).hasSizeGreaterThan(1);
    assertThat(doc.parts().get(1).label()).isEqualTo("section Big, part 2");
    int total = doc.parts().stream().mapToInt(p -> p.text().replaceAll("\\s", "").length()).sum();
    assertThat(total).isGreaterThanOrEqualTo(10 * 400 * 4);
  }

  @Test
  void deeplyNestedMarkupNeverOverflowsTheStack() {
    String html = "<html><body>" + "<div>".repeat(5_000) + "deep text" + "</div>".repeat(5_000) + "</body></html>";
    try {
      assertThat(read(utf8(html)).parts()).isNotEmpty();
    } catch (dev.alvo.pieria.documents.read.UnreadableDocumentException acceptable) {
      // refusing is allowed; an escaping StackOverflowError is not
    }
  }

  @Test
  void sectionsHelperAddsPrefixAndLocator() {
    List<ReadPart> parts =
        HtmlReader.sections(
            "intro\n\n# Arrival\n\nbody", Map.of("chapter", "The Harbour"), "chapter 4 — The Harbour", ReadLimits.standard());
    assertThat(parts)
        .extracting(ReadPart::label)
        .containsExactly("chapter 4 — The Harbour", "chapter 4 — The Harbour · section Arrival");
    assertThat(parts.get(1).locator())
        .containsEntry("chapter", "The Harbour")
        .containsEntry("section", "Arrival");
    assertThat(parts.get(0).locator()).containsOnlyKeys("chapter");
  }

  private boolean recognizes(String s) {
    return reader().recognizes(Probe.of(utf8(s), null, ReadLimits.standard()));
  }

  @Test
  void aPageWithMoreElementsThanTheLimitIsRefusedBeforeItIsParsed() {
    byte[] dense = utf8("<html><head><title>t</title></head><body>" + "<p>a</p>".repeat(600_000) + "</body></html>");

    long started = System.nanoTime();
    assertThatThrownBy(() -> read(dense))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
  }

  /**
   * Comments, bogus comments and stray end tags build no element, but jsoup still makes a node for
   * each, and one for the text between them: every markup start counts against the limit.
   */
  @ParameterizedTest
  @ValueSource(strings = {"a<!---->", "<?x>", "<!x>", "a</x>"})
  void aPageWithMoreMarkupThanTheLimitIsRefusedBeforeItIsParsed(String unit) {
    byte[] dense = utf8("<html><head><title>t</title></head><body>" + unit.repeat(600_000) + "</body></html>");

    long started = System.nanoTime();
    assertThatThrownBy(() -> read(dense))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
  }

  @Test
  void aPageLargerThanTheMarkupLimitIsRefused() {
    byte[] page = utf8("<html><head><title>t</title></head><body><p>" + "word ".repeat(400) + "</p></body></html>");
    ReadLimits limits = ReadLimits.standard().withMarkup(1_000, 500_000);

    assertThatThrownBy(
            () -> new HtmlReader().read(new ReadInput(page, "a.html", null, limits)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }
}
