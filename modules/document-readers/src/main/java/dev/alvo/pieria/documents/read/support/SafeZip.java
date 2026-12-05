package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * A zip read eagerly within the {@link ReadLimits}: entry count, bytes per entry and bytes in
 * total are counted while inflating, never taken from the declared sizes.
 */
public final class SafeZip {

  /** Receives each entry of a {@link #scan}; {@code content} is null when it was not captured. */
  @FunctionalInterface
  public interface EntryVisitor {
    void entry(String name, byte[] content);
  }

  private final Map<String, byte[]> entries;

  private SafeZip(Map<String, byte[]> entries) {
    this.entries = entries;
  }

  /** Read every entry; a limit breach or a broken zip is an {@link UnreadableDocumentException}. */
  public static SafeZip open(byte[] bytes, ReadLimits limits) {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    try {
      scan(
          bytes,
          limits,
          name -> true,
          limits.maxEntryBytes(),
          (name, content) -> {
            if (entries.put(name, content) != null) {
              throw new UncheckedDuplicate(name);
            }
          });
    } catch (UncheckedDuplicate duplicate) {
      throw new UnreadableDocumentException("the file could not be read", duplicate);
    } catch (ZipException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    } catch (LimitExceededException tooLarge) {
      throw new UnreadableDocumentException("the file is too large to read safely", tooLarge);
    } catch (IOException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
    return new SafeZip(entries);
  }

  /** Entry names in file order. */
  public List<String> names() {
    return List.copyOf(entries.keySet());
  }

  /** The entry's bytes, or null if absent. */
  public byte[] bytes(String name) {
    return entries.get(name);
  }

  /** The entry as UTF-8 text, or null if absent. */
  public String text(String name) {
    byte[] content = entries.get(name);
    return content == null ? null : new String(content, StandardCharsets.UTF_8);
  }

  private static final class UncheckedDuplicate extends RuntimeException {
    UncheckedDuplicate(String name) {
      super("duplicate zip entry: " + name);
    }
  }

  /** Thrown by {@link #scan} when an inflate limit is crossed. */
  public static final class LimitExceededException extends IOException {
    LimitExceededException(String message) {
      super(message);
    }
  }

  /**
   * Inflate {@code bytes} entry by entry, counting what is actually produced. Entries whose name
   * passes {@code capture} are kept (at most {@code captureLimit} bytes each, else a limit
   * breach); the others are drained and counted only. {@code visitor} sees every entry.
   *
   * @throws LimitExceededException when entries, per-entry bytes or total bytes pass the limits
   * @throws IOException for a corrupt or truncated zip
   */
  public static void scan(
      byte[] bytes,
      ReadLimits limits,
      Predicate<String> capture,
      long captureLimit,
      EntryVisitor visitor)
      throws IOException {
    try (var in = new ZipInputStream(new ByteArrayInputStream(bytes))) {
      long total = 0;
      int count = 0;
      byte[] buffer = new byte[8192];
      ZipEntry entry;
      while ((entry = in.getNextEntry()) != null) {
        if (++count > limits.maxZipEntries()) {
          throw new LimitExceededException("too many zip entries");
        }
        String name = entry.getName();
        boolean keep = capture.test(name);
        var content = keep ? new ByteArrayOutputStream() : null;
        long entryBytes = 0;
        int n;
        while ((n = in.read(buffer)) > 0) {
          entryBytes += n;
          total += n;
          if (entryBytes > limits.maxEntryBytes() || total > limits.maxTotalBytes()) {
            throw new LimitExceededException("zip exceeds the inflate limits");
          }
          if (keep) {
            if (entryBytes > captureLimit) {
              throw new LimitExceededException("zip entry too large");
            }
            content.write(buffer, 0, n);
          }
        }
        visitor.entry(name, keep ? content.toByteArray() : null);
      }
    } catch (IllegalArgumentException malformedName) {
      throw new ZipException(malformedName.getMessage());
    }
  }
}
