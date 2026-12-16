package dev.alvo.pieria.cli.modules.stack;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Compose file built into this CLI. The build copies the repository's {@code compose.yaml} with
 * the image tag already pinned to the CLI's release, so the CLI never chooses a version itself; it
 * only applies the registry and tag overrides a user passed to {@code pieria setup}.
 */
public final class ComposeTemplate {

  public static final String HEADER = """
    # Managed by the pieria CLI and pinned to its release. `pieria setup`, `pieria start` and
    # `pieria update` overwrite this file. Put your changes in compose.override.yaml.
    """;

  private static final String RESOURCE = "/compose/compose.yaml";
  private static final Pattern DAEMON_IMAGE = Pattern.compile("image:\\s*\\S+/pieria-daemon:(\\S+)");

  private final String text;
  private final String pinnedTag;

  private ComposeTemplate(String text) {
    this.text = text;
    Matcher matcher = DAEMON_IMAGE.matcher(text);
    if (!matcher.find()) {
      throw new IllegalStateException("The embedded Compose file names no pieria-daemon image.");
    }
    this.pinnedTag = matcher.group(1);
  }

  /** The Compose file embedded at build time. */
  public static ComposeTemplate embedded() {
    try (InputStream in = ComposeTemplate.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("This CLI build carries no Compose file (" + RESOURCE + ").");
      }
      return new ComposeTemplate(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The release tag this CLI was built for, or {@code dev} for a local build. */
  public String pinnedTag() {
    return pinnedTag;
  }

  /** The tag the images get once {@code settings} are applied. */
  public String renderedTag(ManagedSettings settings) {
    return settings.imageTag() == null ? pinnedTag : settings.imageTag();
  }

  /** The file to write into the managed directory: the header, then the pinned file with overrides. */
  public String render(ManagedSettings settings) {
    String tag = renderedTag(settings);
    String body = text;
    for (String service : new String[] {"daemon", "console"}) {
      String from = ManagedSettings.DEFAULT_REGISTRY + "/pieria-" + service + ":" + pinnedTag;
      String to = settings.effectiveRegistry() + "/pieria-" + service + ":" + tag;
      body = body.replace(from, to);
    }
    return HEADER + body;
  }
}
