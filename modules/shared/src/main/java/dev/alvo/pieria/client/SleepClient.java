package dev.alvo.pieria.client;

import dev.alvo.pieria.api.response.SleepStartResponse;
import dev.alvo.pieria.api.response.SleepStatusResponse;
import dev.alvo.pieria.client.exception.DaemonConflictException;

import java.time.Duration;
import java.util.Map;

/**
 * Client for sleep: start the async run (or learn the one already running) and read a profile's
 * sleep status.
 */
public final class SleepClient {
  private final DaemonTransport transport;

  SleepClient(DaemonTransport transport) {
    this.transport = transport;
  }

  public SleepClient(String baseUrl) {
    this(new DaemonTransport(baseUrl));
  }

  public SleepClient(String baseUrl, ClientIdentity identity) {
    this(new DaemonTransport(baseUrl, identity));
  }

  /**
   * Start a sleep run for the profile, optionally capped at {@code limit} memories. When a sleep is
   * already running the daemon answers {@code 409} with the running task's id; that is returned as a
   * normal response with {@code alreadyRunning} set, not thrown.
   */
  public SleepStartResponse start(String profile, Integer limit) {
    String path = DaemonTransport.withQuery(
      "/v1/profiles/" + DaemonTransport.segment(profile) + "/sleep/async",
      "limit", limit == null ? null : String.valueOf(limit));
    try {
      // No request body; send an empty JSON object (the endpoint takes no @RequestBody).
      return transport.parse(transport.post(path, Map.of(), Duration.ofSeconds(10)), SleepStartResponse.class);
    } catch (DaemonConflictException e) {
      return transport.parse(e.body(), SleepStartResponse.class);
    }
  }

  /** How many memories have never slept, whether a run is due, and the last run, without the model. */
  public SleepStatusResponse status(String profile) {
    String path = "/v1/profiles/" + DaemonTransport.segment(profile) + "/sleep";
    return transport.parse(transport.get(path, Duration.ofSeconds(10)), SleepStatusResponse.class);
  }
}
