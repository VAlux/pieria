package dev.alvo.pieria.documents.read.support;

import static java.nio.charset.StandardCharsets.UTF_16;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import org.junit.jupiter.api.Test;

class TextDecodingTests {

  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = (byte) values[i];
    }
    return out;
  }

  @Test
  void stripsUtf8Bom() {
    assertThat(TextDecoding.decode(bytes(0xEF, 0xBB, 0xBF, 'h', 'i'))).isEqualTo("hi");
  }

  @Test
  void decodesUtf16WithBom() {
    assertThat(TextDecoding.decode("hé".getBytes(UTF_16))).isEqualTo("hé");
  }

  @Test
  void fallsBackToWindows1252() {
    assertThat(TextDecoding.decode(bytes(0x93, 'q', 0x94, ' ', 0x80))).isEqualTo("“q” €");
  }

  @Test
  void refusesBinary() {
    assertThatThrownBy(() -> TextDecoding.decode(bytes('a', 0, 'b')))
        .isInstanceOf(UnreadableDocumentException.class);
  }
}
