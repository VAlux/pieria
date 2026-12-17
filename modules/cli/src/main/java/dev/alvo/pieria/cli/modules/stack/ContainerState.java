package dev.alvo.pieria.cli.modules.stack;

/** One container of the {@code pieria} Compose project, as {@code docker compose ps} reports it. */
public record ContainerState(String service, String state, String health, String image) {

  /** The image tag (text after the last {@code :} that follows the last {@code /}), or empty. */
  public String tag() {
    if (image == null) {
      return "";
    }
    int slash = image.lastIndexOf('/');
    int colon = image.lastIndexOf(':');
    return colon > slash ? image.substring(colon + 1) : "";
  }
}
