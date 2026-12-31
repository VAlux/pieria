package dev.alvo.pieria.cli.modules.filecontext;

import java.nio.file.Path;

/**
 * One person's decision to let one harness ask for memories by itself while it works in one checkout.
 *
 * @param root       the checkout's real path; paths are sent relative to it
 * @param repository the daemon's id for the checkout
 * @param timeoutMs  how long one hook may take from its start to its end
 */
public record FileBinding(Path root, String harness, String profile, String repository, String daemonUrl, int timeoutMs) {

  public static final int DEFAULT_TIMEOUT_MS = 200;
  public static final int MAX_TIMEOUT_MS = 5000;
}
