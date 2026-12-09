package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.Fixtures.EpubChapter;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class EpubReaderTests extends DocumentReaderContractTests {

  private static final String NAV =
      "<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><body>"
          + "<nav epub:type=\"toc\"><ol><li><a href=\"ch1.xhtml\">The Harbour</a></li>"
          + "<li><a href=\"ch2.xhtml#a\">Inland</a></li></ol></nav></body></html>";
  private static final String NCX =
      "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\"><navMap>"
          + "<navPoint id=\"n1\"><navLabel><text>The Harbour</text></navLabel><content src=\"ch1.xhtml\"/></navPoint>"
          + "<navPoint id=\"n2\"><navLabel><text>Inland</text></navLabel><content src=\"ch2.xhtml#a\"/></navPoint>"
          + "</navMap></ncx>";

  private static List<EpubChapter> chapters() {
    return List.of(
        new EpubChapter(
            "ch1.xhtml", Fixtures.xhtml("<p>Gulls over the quay.</p><h2>Arrival</h2><p>The ferry docked.</p>")),
        new EpubChapter("ch2.xhtml", Fixtures.xhtml("<h1>Plains</h1><p>Wheat for miles.</p>")));
  }

  private static ReadDocument read(byte[] bytes) {
    return new EpubReader().read(new ReadInput(bytes, "b.epub", null, ReadLimits.standard()));
  }

  @Override
  protected DocumentReader reader() {
    return new EpubReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("b.epub", Fixtures.epub(chapters(), NAV, null, null)));
  }

  @Override
  protected List<byte[]> malformed() {
    var noContainer = new LinkedHashMap<String, String>();
    noContainer.put("mimetype", "application/epub+zip");
    return List.of(new byte[] {'P', 'K', 3, 4, 1, 2}, Fixtures.zip(noContainer));
  }

  @Test
  void spineOrderAndTocNames() {
    ReadDocument doc = read(Fixtures.epub(chapters(), NAV, null, null));
    assertThat(doc.title()).isEqualTo("Test Book");
    assertThat(doc.date()).isEqualTo(Instant.parse("2020-01-02T00:00:00Z"));
    assertThat(doc.parts())
        .extracting(ReadPart::label)
        .containsExactly(
            "chapter 1 — The Harbour",
            "chapter 1 — The Harbour · section Arrival",
            "chapter 2 — Inland · section Plains");
    assertThat(doc.parts().get(1).locator())
        .containsEntry("chapter", "The Harbour")
        .containsEntry("section", "Arrival");
    assertThat(doc.parts().get(0).locator()).containsOnlyKeys("chapter");
    assertThat(doc.parts().get(0).text()).contains("Gulls over the quay.");
  }

  @Test
  void ncxNamesForEpub2() {
    ReadDocument doc = read(Fixtures.epub(chapters(), null, NCX, null));
    assertThat(doc.parts().get(0).label()).isEqualTo("chapter 1 — The Harbour");
    assertThat(doc.parts().get(2).label()).isEqualTo("chapter 2 — Inland · section Plains");
  }

  @Test
  void ncxWithAStandardDoctypeNamesChapters() {
    String ncx =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" "
            + "\"http://www.daisy.org/z3986/2005/ncx-2005-1.dtd\">" + NCX;
    ReadDocument doc = read(Fixtures.epub(chapters(), null, ncx, null));
    assertThat(doc.parts().get(0).label()).isEqualTo("chapter 1 — The Harbour");
    assertThat(doc.parts().get(2).label()).isEqualTo("chapter 2 — Inland · section Plains");
  }

  @Test
  void ncxEntityDeclarationsAreNeverFetchedOrExpanded() throws Exception {
    var requests = new java.util.concurrent.atomic.AtomicInteger();
    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    try {
      String ncx =
          "<!DOCTYPE ncx [<!ENTITY x SYSTEM \"http://127.0.0.1:" + server.getAddress().getPort()
              + "/x\"><!ENTITY y \"EXPANDED\">]>"
              + "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\"><navMap><navPoint id=\"n1\">"
              + "<navLabel><text>Harbour &x; &y; end</text></navLabel><content src=\"ch1.xhtml\"/></navPoint></navMap></ncx>";
      ReadDocument doc = read(Fixtures.epub(chapters(), null, ncx, null));
      assertThat(requests).hasValue(0);
      assertThat(doc.parts().get(0).label())
          .isEqualTo("chapter 1 — Harbour &x; &y; end")
          .doesNotContain("EXPANDED");
    } finally {
      server.stop(0);
    }
  }

  @Test
  void firstHeadingWhenNoToc() {
    ReadDocument doc = read(Fixtures.epub(chapters(), null, null, null));
    assertThat(doc.parts().get(0).label()).isEqualTo("chapter 1 — Arrival");
    assertThat(doc.parts().get(2).label()).isEqualTo("chapter 2 — Plains · section Plains");
  }

  @Test
  void chapterNumberWhenNothingNamesIt() {
    ReadDocument doc =
        read(Fixtures.epub(List.of(new EpubChapter("a.xhtml", Fixtures.xhtml("<p>just text</p>"))), null, null, null));
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("chapter 1");
    assertThat(doc.parts().get(0).locator()).containsEntry("chapter", "chapter 1");
  }

  @Test
  void nonLinearItemsAreSkippedAndRepeatedItemsReadOnce() {
    var list =
        List.of(
            new EpubChapter("a.xhtml", Fixtures.xhtml("<h1>A</h1><p>alpha</p>")),
            new EpubChapter("b.xhtml", Fixtures.xhtml("<h1>B</h1><p>beta</p>"), false),
            new EpubChapter("c.xhtml", Fixtures.xhtml("<h1>C</h1><p>gamma</p>")));
    byte[] bytes =
        Fixtures.epub(
            "<dc:title>T</dc:title>", list, null, null, null, "<itemref idref=\"c1\"/><itemref idref=\"c3\"/>");
    ReadDocument doc = read(bytes);
    assertThat(doc.parts())
        .extracting(ReadPart::label)
        .containsExactly("chapter 1 — A · section A", "chapter 2 — C · section C");
  }

  @Test
  void spineItemsCannotEscapeThePackage() {
    var files = new LinkedHashMap<String, String>();
    files.put("mimetype", "application/epub+zip");
    files.put(
        "META-INF/container.xml",
        "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\"><rootfiles>"
            + "<rootfile full-path=\"OEBPS/content.opf\"/></rootfiles></container>");
    files.put("secret.xhtml", Fixtures.xhtml("<p>outside</p>"));
    files.put("OEBPS/in.xhtml", Fixtures.xhtml("<p>inside</p>"));
    files.put(
        "OEBPS/content.opf",
        "<package xmlns=\"http://www.idpf.org/2007/opf\"><manifest>"
            + "<item id=\"x\" href=\"../secret.xhtml\" media-type=\"application/xhtml+xml\"/>"
            + "<item id=\"y\" href=\"../../../etc/passwd\" media-type=\"application/xhtml+xml\"/>"
            + "<item id=\"i\" href=\"in.xhtml\" media-type=\"application/xhtml+xml\"/></manifest>"
            + "<spine><itemref idref=\"x\"/><itemref idref=\"y\"/><itemref idref=\"i\"/></spine></package>");
    ReadDocument doc = read(Fixtures.zip(files));
    String all = String.join("\n", doc.parts().stream().map(ReadPart::text).toList());
    assertThat(all).contains("inside");
  }

  @Test
  void packageMetadataWithADoctypeIsRefused() {
    var files = new LinkedHashMap<String, String>();
    files.put("mimetype", "application/epub+zip");
    files.put(
        "META-INF/container.xml",
        "<!DOCTYPE c [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><container><rootfiles>"
            + "<rootfile full-path=\"c.opf\"/></rootfiles></container>");
    assertThatThrownBy(() -> read(Fixtures.zip(files))).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void modifiedMetaBeatsDcDate() {
    byte[] bytes =
        Fixtures.epub(
            "<dc:title>T</dc:title><dc:date>2001-01-01</dc:date>"
                + "<meta property=\"dcterms:modified\">2022-05-06T07:08:09Z</meta>",
            chapters(),
            null,
            null,
            null,
            null);
    assertThat(read(bytes).date()).isEqualTo(Instant.parse("2022-05-06T07:08:09Z"));
  }

  @Test
  void drmRefused() {
    String enc =
        "<encryption xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
            + "<EncryptedData xmlns=\"http://www.w3.org/2001/04/xmlenc#\"><CipherData>"
            + "<CipherReference URI=\"OEBPS/ch1.xhtml\"/></CipherData></EncryptedData></encryption>";
    assertThatThrownBy(() -> read(Fixtures.epub(chapters(), NAV, null, enc)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessageContaining("protected by DRM");
  }

  @Test
  void fontObfuscationAllowed() {
    String enc =
        "<encryption xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
            + "<EncryptedData xmlns=\"http://www.w3.org/2001/04/xmlenc#\"><CipherData>"
            + "<CipherReference URI=\"fonts/Body.otf\"/></CipherData></EncryptedData></encryption>";
    assertThat(read(Fixtures.epub(chapters(), NAV, null, enc)).parts()).isNotEmpty();
  }

  @Test
  void recognizedByMimetypeFirstEntryOnly() {
    assertThat(reader().signatureOnly()).isTrue();
    var wrongOrder = new LinkedHashMap<String, String>();
    wrongOrder.put("a.txt", "x");
    wrongOrder.put("mimetype", "application/epub+zip");
    assertThat(reader().recognizes(Probe.of(Fixtures.zip(wrongOrder), null, ReadLimits.standard()))).isFalse();
  }

  @Test
  void aBookWhoseTextOutgrowsTheBudgetIsRefused() {
    // 150 nested quotes prefix every line, so a small page renders to far more text than its bytes.
    String page = "<blockquote>".repeat(150) + "a<br>".repeat(2000);
    ReadLimits limits = new ReadLimits(10_000, 100L << 20, 100_000, 1_000, 2_000_000L, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
    byte[] book = Fixtures.epub(List.of(new EpubChapter("c.xhtml", Fixtures.xhtml(page))), null, null, null);
    assertThatThrownBy(() -> new EpubReader().read(new ReadInput(book, "b.epub", null, limits)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessageContaining("too large");
  }

  @Test
  void aSmallBookWhoseChapterHoldsMoreElementsThanTheLimitIsRefused() {
    String chapter = Fixtures.xhtml("<p>a</p>".repeat(600_000));
    byte[] book = Fixtures.epub(List.of(new EpubChapter("c.xhtml", chapter)), null, null, null);

    assertThat(book.length).isLessThan(100_000);
    assertThatThrownBy(() -> read(book))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @ParameterizedTest
  @ValueSource(strings = {"a<!---->", "<?x>"})
  void aSmallBookWhoseChapterHoldsMoreMarkupThanTheLimitIsRefused(String unit) {
    String chapter = Fixtures.xhtml(unit.repeat(600_000));
    byte[] book = Fixtures.epub(List.of(new EpubChapter("c.xhtml", chapter)), null, null, null);

    assertThat(book.length).isLessThan(100_000);
    assertThatThrownBy(() -> read(book))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }

  @Test
  void aTableOfContentsWithMoreMarkupThanTheLimitIsRefused() {
    String chapter = Fixtures.xhtml("<p>short</p>");
    String nav = "<html><body><nav epub:type=\"toc\"><ol><li><a href=\"c.xhtml\">Chapter</a></li>"
        + "a<!---->".repeat(2_000) + "</ol></nav></body></html>";
    String ncx = "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\"><navMap>"
        + "<navPoint id=\"n1\"><navLabel><text>Chapter</text></navLabel><content src=\"c.xhtml\"/></navPoint>"
        + "<?x?>".repeat(2_000) + "</navMap></ncx>";
    ReadLimits limits = ReadLimits.standard().withMarkup(25L << 20, 1_000);

    for (byte[] book : List.of(
        Fixtures.epub(List.of(new EpubChapter("c.xhtml", chapter)), nav, null, null),
        Fixtures.epub(List.of(new EpubChapter("c.xhtml", chapter)), null, ncx, null))) {
      assertThatThrownBy(() -> new EpubReader().read(new ReadInput(book, "b.epub", null, limits)))
          .isInstanceOf(UnreadableDocumentException.class)
          .hasMessage("the file is too large to read safely");
    }
  }

  @Test
  void aTableOfContentsLargerThanTheMarkupLimitIsRefused() {
    String nav = "<html><body><nav epub:type=\"toc\"><ol>"
        + "<li><a href=\"c.xhtml\">Chapter</a></li>".repeat(200) + "</ol></nav></body></html>";
    byte[] book = Fixtures.epub(List.of(new EpubChapter("c.xhtml", Fixtures.xhtml("<p>short</p>"))), nav, null, null);
    ReadLimits limits = ReadLimits.standard().withMarkup(2_000, 500_000);

    assertThatThrownBy(() -> new EpubReader().read(new ReadInput(book, "b.epub", null, limits)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessage("the file is too large to read safely");
  }
}
