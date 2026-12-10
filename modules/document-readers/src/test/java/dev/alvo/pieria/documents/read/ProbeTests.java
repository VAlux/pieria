package dev.alvo.pieria.documents.read;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class ProbeTests {

  private static byte[] zip(String... namesAndSizes) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(out)) {
      for (int i = 0; i < namesAndSizes.length; i += 2) {
        zip.putNextEntry(new ZipEntry(namesAndSizes[i]));
        zip.write(new byte[Integer.parseInt(namesAndSizes[i + 1])]);
        zip.closeEntry();
      }
    }
    return out.toByteArray();
  }

  private static ReadLimits limits(int entries, long entryBytes, long totalBytes) {
    return new ReadLimits(entries, entryBytes, totalBytes, 1_000, 2_000_000, 7_000, 50, 50, 32_000_000L, 25L << 20, 500_000, 500_000, 32L << 20);
  }

  @Test
  void withinLimitsEntriesAreListed() throws IOException {
    Probe probe = Probe.of(zip("a", "10", "b", "10"), null, limits(5, 100, 1_000));
    assertThat(probe.zipEntries()).containsExactly("a", "b");
  }

  @Test
  void entryInflatingPastTheLimitIsTreatedAsCorrupt() throws IOException {
    Probe probe = Probe.of(zip("a", "10", "big", "5000"), null, limits(5, 1_000, 1_000_000));
    assertThat(probe.isZip()).isTrue();
    assertThat(probe.zipEntries()).isEmpty();
  }

  @Test
  void totalInflatingPastTheLimitIsTreatedAsCorrupt() throws IOException {
    Probe probe = Probe.of(zip("a", "600", "b", "600"), null, limits(5, 1_000, 1_000));
    assertThat(probe.isZip()).isTrue();
    assertThat(probe.zipEntries()).isEmpty();
  }

  @Test
  void tooManyEntriesIsTreatedAsCorrupt() throws IOException {
    Probe probe = Probe.of(zip("a", "1", "b", "1", "c", "1"), null, limits(2, 100, 1_000));
    assertThat(probe.isZip()).isTrue();
    assertThat(probe.zipEntries()).isEmpty();
  }
}
