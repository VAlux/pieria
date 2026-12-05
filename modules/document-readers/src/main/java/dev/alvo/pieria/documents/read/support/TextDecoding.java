package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Decodes text bytes: UTF-8 (BOM stripped), UTF-16 when it has a BOM, otherwise Windows-1252 through
 * a small table over ISO-8859-1 so the native image needs no extra charset. A NUL byte in the first
 * 8 KB means the file is binary and is refused.
 */
public final class TextDecoding {

  private static final int HEAD_BYTES = 8 * 1024;
  // Unicode code points of bytes 0x80..0x9F in Windows-1252; U+FFFD where undefined.
  private static final char[] CP1252_HIGH = {
    0x20AC, 0xFFFD, 0x201A, 0x0192, 0x201E, 0x2026, 0x2020, 0x2021,
    0x02C6, 0x2030, 0x0160, 0x2039, 0x0152, 0xFFFD, 0x017D, 0xFFFD,
    0xFFFD, 0x2018, 0x2019, 0x201C, 0x201D, 0x2022, 0x2013, 0x2014,
    0x02DC, 0x2122, 0x0161, 0x203A, 0x0153, 0xFFFD, 0x017E, 0x0178
  };

  private TextDecoding() {}

  /**
   * Would {@link #decode} accept these bytes as text? False for bytes with a binary-format signature
   * or a NUL in the head (unless the bytes start with a UTF-16 BOM).
   */
  public static boolean looksLikeText(Probe probe) {
    if (probe.hasBinarySignature()) {
      return false;
    }
    if (probe.startsWith((byte) 0xFE, (byte) 0xFF) || probe.startsWith((byte) 0xFF, (byte) 0xFE)) {
      return true;
    }
    return probe.headAscii().indexOf('\0') < 0;
  }

  public static String decode(byte[] bytes) {
    if (hasBom(bytes, 0xFE, 0xFF) || hasBom(bytes, 0xFF, 0xFE)) {
      String text = new String(bytes, StandardCharsets.UTF_16);
      return text;
    }
    requireNoNul(bytes);
    int offset = hasBom(bytes, 0xEF, 0xBB) && bytes.length >= 3 && (bytes[2] & 0xFF) == 0xBF ? 3 : 0;
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
          .toString();
    } catch (CharacterCodingException notUtf8) {
      return windows1252(bytes, offset);
    }
  }

  private static boolean hasBom(byte[] bytes, int first, int second) {
    return bytes.length >= 2 && (bytes[0] & 0xFF) == first && (bytes[1] & 0xFF) == second;
  }

  /** The character for one Windows-1252 byte (0..255); U+FFFD for the five undefined bytes. */
  public static char windows1252Char(int b) {
    return b >= 0x80 && b <= 0x9F ? CP1252_HIGH[b - 0x80] : (char) b;
  }

  /** Every byte as Windows-1252, whatever the content; for pages whose declared charset says so. */
  public static String decodeWindows1252(byte[] bytes) {
    requireNoNul(bytes);
    return windows1252(bytes, 0);
  }

  private static void requireNoNul(byte[] bytes) {
    int head = Math.min(bytes.length, HEAD_BYTES);
    for (int i = 0; i < head; i++) {
      if (bytes[i] == 0) {
        throw new UnreadableDocumentException("this file looks binary, not text");
      }
    }
  }

  private static String windows1252(byte[] bytes, int offset) {
    var out = new StringBuilder(bytes.length - offset);
    for (int i = offset; i < bytes.length; i++) {
      int b = bytes[i] & 0xFF;
      out.append(windows1252Char(b));
    }
    return out.toString();
  }
}
