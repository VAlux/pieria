package dev.alvo.pieria.api.response;

import java.util.List;

/**
 * Local operational status for the daemon. Intended for localhost use; no provider URLs, tokens, or
 * secrets are included. {@code slots} names each slot's providers and models and which member is
 * serving.
 *
 * <p>{@code vectorSearch} reports whether the sqlite-vec extension actually loaded. Vector search
 * degrades silently to FTS-only when it does not, so this is the one signal that distinguishes a
 * fully working daemon from a quietly reduced one — the CI smoke test asserts on it.
 */
public record StatusResponse(String status,
                             String databasePath,
                             String backend,
                             boolean vectorSearch,
                             List<SlotsResponse.SlotView> slots,
                             Long vectorizationOutboxDepth,
                             Setup setup,
                             String host,
                             int port,
                             int apiVersion,
                             String daemonVersion,
                             Restart restart,
                             boolean dockerMode) {

  /**
   * Whether the console may restart the daemon: only when a service manager relaunches it after
   * exit ({@code mechanism} is {@code launchd} or {@code systemd}); otherwise {@code pieria daemon
   * restart} from a terminal is the way.
   */
  public record Restart(boolean supported, String mechanism) {
  }


  public record Setup(boolean enabled,
                      boolean directoriesReady,
                      boolean databaseParentReady,
                      String modelStatus,
                      String modelPullPolicy,
                      String configDir,
                      String logsDir,
                      String runtimeDir) {
  }
}
