package dev.alvo.pieria.documents.read.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class SafeZipTests {

  private static ReadLimits limits(int entries, long entryBytes, long totalBytes) {
    return new ReadLimits(entries, entryBytes, totalBytes, 1_000, 2_000_000, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
  }

  /** Streams {@code megabytes} MB of zeros through the deflater: tiny on disk, never in memory. */
  private static byte[] zeros(int megabytes) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(out)) {
      zip.setLevel(Deflater.BEST_COMPRESSION);
      zip.putNextEntry(new ZipEntry("bomb.bin"));
      byte[] chunk = new byte[1 << 20];
      for (int i = 0; i < megabytes; i++) {
        zip.write(chunk);
      }
      zip.closeEntry();
    }
    return out.toByteArray();
  }

  @Test
  void readsEntriesByNameInFileOrder() {
    var entries = new LinkedHashMap<String, String>();
    entries.put("b.txt", "second");
    entries.put("a.txt", "héllo");
    SafeZip zip = SafeZip.open(Fixtures.zip(entries), ReadLimits.standard());
    assertThat(zip.names()).containsExactly("b.txt", "a.txt");
    assertThat(zip.text("a.txt")).isEqualTo("héllo");
    assertThat(zip.bytes("b.txt")).isEqualTo("second".getBytes());
    assertThat(zip.bytes("missing")).isNull();
    assertThat(zip.text("missing")).isNull();
  }

  @Test
  void zipBombIsUnreadable() throws IOException {
    byte[] bomb = zeros(101);
    assertThat(bomb.length).isLessThan(1 << 20);
    var started = System.nanoTime();
    assertThatThrownBy(() -> SafeZip.open(bomb, limits(10, 1 << 20, 200L << 20)))
        .isInstanceOf(UnreadableDocumentException.class)
        .hasMessageContaining("too large");
    assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2_000);
  }

  @Test
  void totalPastTheLimitIsUnreadable() throws IOException {
    var entries = new LinkedHashMap<String, String>();
    entries.put("a", "x".repeat(600));
    entries.put("b", "x".repeat(600));
    assertThatThrownBy(() -> SafeZip.open(Fixtures.zip(entries), limits(10, 1_000, 1_000)))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void tooManyEntriesIsUnreadable() throws IOException {
    var out = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(out)) {
      for (int i = 0; i < 10_001; i++) {
        zip.putNextEntry(new ZipEntry("e" + i));
        zip.closeEntry();
      }
    }
    assertThatThrownBy(() -> SafeZip.open(out.toByteArray(), ReadLimits.standard()))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void truncatedZipIsUnreadable() {
    var entries = new LinkedHashMap<String, String>();
    var noise = new java.util.Random(7);
    var text = new StringBuilder();
    for (int i = 0; i < 5_000; i++) {
      text.append((char) ('a' + noise.nextInt(26)));
    }
    entries.put("a", text.toString());
    byte[] whole = Fixtures.zip(entries);
    byte[] cut = java.util.Arrays.copyOf(whole, whole.length / 2);
    assertThatThrownBy(() -> SafeZip.open(cut, ReadLimits.standard()))
        .isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void duplicateEntryNameIsUnreadable() {
    var entries = new LinkedHashMap<String, String>();
    entries.put("a1", "one");
    entries.put("a2", "two");
    byte[] zip = Fixtures.zip(entries);
    String raw = new String(zip, java.nio.charset.StandardCharsets.ISO_8859_1).replace("a2", "a1");
    byte[] dup = raw.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    assertThatThrownBy(() -> SafeZip.open(dup, ReadLimits.standard()))
        .isInstanceOf(UnreadableDocumentException.class);
  }
}
