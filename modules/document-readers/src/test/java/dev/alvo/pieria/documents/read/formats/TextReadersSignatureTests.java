package dev.alvo.pieria.documents.read.formats;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadLimits;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class TextReadersSignatureTests {

  private static final List<DocumentReader> READERS =
      List.of(new PlainTextReader(), new MarkdownReader(), DelimitedTextReader.csv());

  private static Probe probe(byte[] bytes) {
    return Probe.of(bytes, null, ReadLimits.standard());
  }

  @Test
  void refuseBinaryFormatSignatures() {
    byte[] pdf = "%PDF-1.4 hello".getBytes(StandardCharsets.ISO_8859_1);
    byte[] zip = "PK\u0003\u0004rest".getBytes(StandardCharsets.ISO_8859_1);
    byte[] ole = {
      (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1, 1
    };
    for (DocumentReader reader : READERS) {
      for (byte[] bytes : List.of(pdf, zip, ole)) {
        assertThat(reader.recognizes(probe(bytes))).as(reader.format().id()).isFalse();
      }
    }
  }

  @Test
  void acceptUtf16TextWithABom() {
    byte[] utf16 = "hello, world".getBytes(StandardCharsets.UTF_16);
    for (DocumentReader reader : READERS) {
      assertThat(reader.recognizes(probe(utf16))).as(reader.format().id()).isTrue();
    }
  }
}
