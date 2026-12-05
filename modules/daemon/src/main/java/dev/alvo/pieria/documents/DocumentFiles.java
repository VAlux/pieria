package dev.alvo.pieria.documents;

import dev.alvo.pieria.config.AppDataPathResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The originals of dropped documents, kept under {@code <data root>/documents/<profileId>/<documentId>}
 * so a document can be read again or downloaded. Ids are checked before they touch a path.
 */
@Component
public class DocumentFiles {

  private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

  private final AppDataPathResolver paths;

  public DocumentFiles(AppDataPathResolver paths) {
    this.paths = paths;
  }

  /** Writes to a temporary file in the same folder and moves it into place, so a reader never sees half a file. */
  public void write(String profileId, String documentId, byte[] bytes) {
    Path target = file(profileId, documentId);
    try {
      Files.createDirectories(target.getParent());
      Path temp = Files.createTempFile(target.getParent(), ".upload-", ".tmp");
      try {
        Files.write(temp, bytes);
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } finally {
        Files.deleteIfExists(temp);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public byte[] read(String profileId, String documentId) {
    try {
      return Files.readAllBytes(file(profileId, documentId));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public boolean exists(String profileId, String documentId) {
    return Files.isRegularFile(file(profileId, documentId));
  }

  public void delete(String profileId, String documentId) {
    try {
      Files.deleteIfExists(file(profileId, documentId));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public void deleteProfile(String profileId) {
    Path folder = folder(profileId);
    if (!Files.exists(folder)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(folder)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private Path folder(String profileId) {
    return paths.resolve().root().resolve("documents").resolve(safe(profileId, "profile id"));
  }

  private Path file(String profileId, String documentId) {
    return folder(profileId).resolve(safe(documentId, "document id"));
  }

  private static String safe(String id, String what) {
    if (id == null || !SAFE_ID.matcher(id).matches()) {
      throw new IllegalArgumentException("invalid " + what + ": " + id);
    }
    return id;
  }
}
