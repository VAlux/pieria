package dev.alvo.pieria.documents.read;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * What a reader may look at to decide whether bytes are its format: built once per input, so
 * readers decide without reopening the bytes. Holds the first 8 KB and, for zips, the entry names
 * plus the small entries readers check.
 */
public final class Probe {

  private static final int HEAD_BYTES = 8 * 1024;
  private static final int MAX_SMALL_ENTRY_BYTES = 1 << 20;
  private static final Set<String> READABLE_ENTRIES =
      Set.of("mimetype", "[Content_Types].xml", "META-INF/container.xml");
  private static final byte[] ZIP_LOCAL = {'P', 'K', 3, 4};
  private static final byte[] ZIP_EMPTY = {'P', 'K', 5, 6};
  private static final byte[] OLE = {
    (byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1
  };

  private final byte[] bytes;
  private final String extension;
  private final boolean zip;
  private final List<String> zipEntries;
  private final java.util.Map<String, String> smallEntries;

  private Probe(
      byte[] bytes,
      String extension,
      boolean zip,
      List<String> zipEntries,
      java.util.Map<String, String> smallEntries) {
    this.bytes = bytes;
    this.extension = extension;
    this.zip = zip;
    this.zipEntries = zipEntries;
    this.smallEntries = smallEntries;
  }

  public static Probe of(byte[] bytes, String fileName, ReadLimits limits) {
    boolean zip = startsWith(bytes, ZIP_LOCAL) || startsWith(bytes, ZIP_EMPTY);
    List<String> names = new ArrayList<>();
    java.util.Map<String, String> small = new java.util.HashMap<>();
    if (zip) {
      scanZip(bytes, limits, names, small);
    }
    return new Probe(bytes, extensionOf(fileName), zip, List.copyOf(names), small);
  }

  /** Lower-case, no dot, {@code ""} if none. */
  public String extension() {
    return extension;
  }

  public boolean startsWith(byte... prefix) {
    return startsWith(bytes, prefix);
  }

  public boolean startsWithAscii(String prefix) {
    return startsWith(prefix.getBytes(StandardCharsets.ISO_8859_1));
  }

  /** The first 8 KB as ISO-8859-1. */
  public String headAscii() {
    return new String(bytes, 0, Math.min(bytes.length, HEAD_BYTES), StandardCharsets.ISO_8859_1);
  }

  public boolean isZip() {
    return zip;
  }

  /** Entry names in file order; empty for non-zips and for corrupt zips. */
  public List<String> zipEntries() {
    return zipEntries;
  }

  /**
   * UTF-8 text of {@code mimetype}, {@code [Content_Types].xml} or {@code META-INF/container.xml};
   * null for any other name or when absent.
   */
  public String zipEntryText(String name) {
    return smallEntries.get(name);
  }

  /**
   * True when the bytes start with a signature of a binary or structured format: {@code %PDF-},
   * {@code {\rtf}, a zip ({@code PK\3\4} or {@code PK\5\6}) or an OLE container. Text-based readers
   * (txt, md, csv, tsv, html) use it to refuse such bytes, since "%PDF-1.4" and "{\rtf1" are
   * otherwise valid text.
   */
  public boolean hasBinarySignature() {
    return startsWithAscii("%PDF-")
        || startsWithAscii("{\\rtf")
        || startsWith(ZIP_LOCAL)
        || startsWith(ZIP_EMPTY)
        || startsWith(OLE);
  }

  private static boolean startsWith(byte[] bytes, byte[] prefix) {
    if (bytes.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  private static String extensionOf(String fileName) {
    if (fileName == null) {
      return "";
    }
    int slash = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
    String name = fileName.substring(slash + 1);
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  private static void scanZip(
      byte[] bytes, ReadLimits limits, List<String> names, java.util.Map<String, String> small) {
    try (var in = new ZipInputStream(new ByteArrayInputStream(bytes))) {
      long total = 0;
      byte[] buffer = new byte[8192];
      ZipEntry entry;
      while ((entry = in.getNextEntry()) != null) {
        if (names.size() >= limits.maxZipEntries()) {
          throw new IOException("too many zip entries");
        }
        String name = entry.getName();
        names.add(name);
        boolean capture = READABLE_ENTRIES.contains(name);
        var content = capture ? new java.io.ByteArrayOutputStream() : null;
        long entryBytes = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
          entryBytes += n;
          total += n;
          if (entryBytes > limits.maxEntryBytes() || total > limits.maxTotalBytes()) {
            throw new IOException("zip exceeds the inflate limits");
          }
          if (capture && content.size() + n <= MAX_SMALL_ENTRY_BYTES) {
            content.write(buffer, 0, n);
          } else if (capture) {
            throw new IOException("zip control entry too large");
          }
        }
        if (capture) {
          small.put(name, content.toString(StandardCharsets.UTF_8));
        }
      }
    } catch (IOException | RuntimeException corrupt) {
      names.clear();
      small.clear();
    }
  }
}
