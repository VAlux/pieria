package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.DocumentReaderContractTests;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RtfReaderTests extends DocumentReaderContractTests {

  private static byte[] rtf(String s) {
    return s.getBytes(StandardCharsets.ISO_8859_1);
  }

  private ReadDocument read(String rtf) {
    return reader().read(new ReadInput(rtf(rtf), "a.rtf", null, ReadLimits.standard()));
  }

  private String text(String rtf) {
    return String.join("\n\n", read(rtf).parts().stream().map(ReadPart::text).toList());
  }

  @Override
  protected DocumentReader reader() {
    return new RtfReader();
  }

  @Override
  protected List<Fixture> fixtures() {
    return List.of(new Fixture("a.rtf", rtf("{\\rtf1\\ansi Hello\\par World\\par}")));
  }

  @Override
  protected List<byte[]> malformed() {
    return List.of(rtf("{\\rtf1 unclosed"), rtf("{\\rtf1 {x}"), rtf("not rtf"));
  }

  @Test
  void hexEscapesAreWindows1252() {
    assertThat(text("{\\rtf1\\ansi caf\\'e9 \\'93q\\'94\\par}")).isEqualTo("café “q”");
  }

  @Test
  void unicodeEscapesSkipFallback() {
    assertThat(text("{\\rtf1\\uc1\\u8364? ok\\par}")).isEqualTo("€ ok");
    assertThat(text("{\\rtf1\\uc2\\u8364\\'80x end\\par}")).isEqualTo("€ end");
    assertThat(text("{\\rtf1\\uc0\\u8364 ok\\par}")).isEqualTo("€ok");
  }

  @Test
  void negativeUnicodeMapsToTheValuePlus65536() {
    assertThat(text("{\\rtf1\\u-3913?\\par}")).isEqualTo("");
  }

  @Test
  void aParagraphBreakEndsTheFallbackSkip() {
    assertThat(read("{\\rtf1\\uc1\\u8364\\par next\\par}").parts())
        .extracting(ReadPart::text)
        .containsExactly("€\n\nnext");
  }

  @Test
  void aControlWordEndsTheFallbackSkip() {
    assertThat(text("{\\rtf1\\uc1\\u8364\\b x\\par}")).isEqualTo("€x");
  }

  @Test
  void bytesAfterTheRootGroupAreIgnored() {
    assertThat(text("{\\rtf1 hello\\par}\0\0\0 junk}")).isEqualTo("hello");
  }

  @Test
  void controlCharactersInTextAreDropped() {
    assertThat(text("{\\rtf1 a\u0001\u0000b\\par}")).isEqualTo("ab");
  }

  @Test
  void hugeUcValueDoesNotLoop() {
    assertThat(text("{\\rtf1\\uc2147483647\\u65? abc\\par}")).isEqualTo("A");
  }

  @Test
  void skipsNonBodyDestinations() {
    String doc =
        "{\\rtf1{\\fonttbl{\\f0 Arial;}}{\\colortbl;\\red0\\green0\\blue0;}"
            + "{\\stylesheet{\\s1 Heading;}}{\\*\\generator Word}{\\pict\\wmetafile8 0102}"
            + "{\\header Head}{\\footer Foot}{\\object{\\*\\objdata 00}}Body\\par}";
    assertThat(text(doc)).isEqualTo("Body");
  }

  @Test
  void infoGivesTitleAndDate() {
    ReadDocument doc =
        read("{\\rtf1{\\info{\\title Plan}{\\revtim\\yr2026\\mo11\\dy2\\hr10\\min5}}Body\\par}");
    assertThat(doc.title()).isEqualTo("Plan");
    assertThat(doc.date()).isEqualTo(Instant.parse("2026-11-02T10:05:00Z"));
    assertThat(doc.parts()).extracting(ReadPart::text).containsExactly("Body");
  }

  @Test
  void invalidDateIsIgnored() {
    assertThat(read("{\\rtf1{\\info{\\revtim\\yr2026\\mo13\\dy2}}x\\par}").date()).isNull();
  }

  @Test
  void outlineLevelsStartSections() {
    ReadDocument doc =
        read(
            "{\\rtf1 Intro\\par\\pard\\outlinelevel0 Pricing\\par\\pard Ten euros\\par"
                + "\\pard\\outlinelevel1 Detail\\par\\pard More\\par}");
    assertThat(doc.parts())
        .extracting(ReadPart::label)
        .containsExactly("beginning", "section Pricing", "section Detail");
    assertThat(doc.parts().get(1).text()).contains("Ten euros");
  }

  @Test
  void withoutOutlineLevelsPartsArePacked() {
    String para = "x".repeat(3000);
    ReadDocument doc = read("{\\rtf1 " + para + "\\par " + para + "\\par " + para + "\\par}");
    assertThat(doc.parts()).extracting(ReadPart::label).containsExactly("part 1", "part 2");
  }

  @Test
  void bodyLinesThatLookLikeHeadingsDoNotSplit() {
    ReadDocument doc = read("{\\rtf1 # not a heading\\par second\\par}");
    assertThat(doc.parts()).hasSize(1);
  }

  @Test
  void lineAndTabAndSymbols() {
    assertThat(text("{\\rtf1 a\\line b\\tab c\\{\\}\\\\\\par}")).isEqualTo("a\nb c{}\\");
  }

  @Test
  void binaryDataIsSkippedNotRead() {
    assertThat(text("{\\rtf1 A{\\pict\\bin4 }}x}}B\\par}")).isEqualTo("AB");
  }

  @Test
  void binBeyondInputIsUnreadable() {
    assertThatThrownBy(() -> read("{\\rtf1 \\bin99999 abc}"))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void overlongParameterIsUnreadable() {
    assertThatThrownBy(() -> read("{\\rtf1 \\u12345678901 x}"))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void deepNestingIsUnreadable() {
    String doc = "{\\rtf1 " + "{".repeat(2000) + "x" + "}".repeat(2000) + "}";
    assertThatThrownBy(() -> read(doc)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void unbalancedBracesUnreadable() {
    assertThatThrownBy(() -> read("{\\rtf1 {a}"))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void longTitleIsCapped() {
    ReadDocument doc = read("{\\rtf1{\\info{\\title " + "t".repeat(500) + "}}x\\par}");
    assertThat(doc.title()).hasSize(ReadPart.MAX_NAME_CHARS);
  }
}
