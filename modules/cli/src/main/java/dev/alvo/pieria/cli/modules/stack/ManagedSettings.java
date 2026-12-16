package dev.alvo.pieria.cli.modules.stack;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * The settings {@code pieria setup} was given that later commands must reproduce when they render the
 * Compose file again: a registry prefix for mirrors and an image tag override for testing. A
 * {@code null} value means the default. The pinned release itself is never stored here; it always
 * comes from the running CLI.
 */
public record ManagedSettings(String registry, String imageTag) {

  public static final String DEFAULT_REGISTRY = "ghcr.io/valux";

  private static final String REGISTRY_KEY = "registry";
  private static final String IMAGE_TAG_KEY = "image-tag";

  public ManagedSettings {
    registry = blankToNull(registry);
    imageTag = blankToNull(imageTag);
  }

  public static ManagedSettings defaults() {
    return new ManagedSettings(null, null);
  }

  /** The settings stored in {@code file}, or {@link #defaults()} when it does not exist. */
  public static ManagedSettings read(Path file) throws IOException {
    if (!Files.isRegularFile(file)) {
      return defaults();
    }
    Properties properties = new Properties();
    try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
      properties.load(reader);
    }
    return new ManagedSettings(properties.getProperty(REGISTRY_KEY), properties.getProperty(IMAGE_TAG_KEY));
  }

  public void write(Path file) throws IOException {
    Properties properties = new Properties();
    if (registry != null) {
      properties.setProperty(REGISTRY_KEY, registry);
    }
    if (imageTag != null) {
      properties.setProperty(IMAGE_TAG_KEY, imageTag);
    }
    try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      properties.store(writer, "Managed by the pieria CLI");
    }
  }

  public ManagedSettings withRegistry(String value) {
    return new ManagedSettings(value, imageTag);
  }

  public ManagedSettings withImageTag(String value) {
    return new ManagedSettings(registry, value);
  }

  public String effectiveRegistry() {
    return registry == null ? DEFAULT_REGISTRY : registry;
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }
}
