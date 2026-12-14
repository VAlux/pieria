package dev.alvo.pieria.client;

import dev.alvo.pieria.api.response.HealthResponse;
import dev.alvo.pieria.api.response.StatusResponse;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.client.exception.DaemonHttpException;
import dev.alvo.pieria.client.exception.DaemonInterruptedException;
import dev.alvo.pieria.client.exception.DaemonTimeoutException;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;

import java.time.Duration;
import java.util.function.IntPredicate;

public final class HealthClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(3);
  private static final String PIERIA_HEALTH_PATH = "/pieria-health";

  private final DaemonTransport transport;

  public record HealthStatusSnapshot(int statusCode, HealthResponse health, StatusResponse status) {
    public boolean healthy() {
      return statusCode >= 200 && statusCode < 300;
    }
  }

  HealthClient(DaemonTransport transport) {
    this.transport = transport;
  }

  public HealthClient(String baseUrl) {
    this(new DaemonTransport(baseUrl));
  }

  public HealthClient(String baseUrl, ClientIdentity identity) {
    this(new DaemonTransport(baseUrl, identity));
  }

  public boolean reachable() {
    try {
      transport.probe(PIERIA_HEALTH_PATH, TIMEOUT);
      return true;
    } catch (DaemonUnavailableException | DaemonTimeoutException | DaemonInterruptedException e) {
      return false;
    }
  }

  public StatusResponse status() {
    return transport.parse(transport.get("/pieria-status", TIMEOUT), StatusResponse.class);
  }

  public HealthStatusSnapshot snapshot() {
    int status = transport.probe(PIERIA_HEALTH_PATH, TIMEOUT);
    String body;
    try {
      body = transport.get(PIERIA_HEALTH_PATH, TIMEOUT);
    } catch (DaemonHttpException e) {
      body = e.body();
    }
    HealthResponse health = body.isBlank() ? null : transport.parse(body, HealthResponse.class);
    StatusResponse detail = null;

    try {
      detail = status();
    } catch (DaemonClientException ignored) {
    }

    return new HealthStatusSnapshot(status, health, detail);
  }

  public boolean awaitReachable(Duration timeout) {
    return await(timeout, _ -> true);
  }

  /** Wait for a successful health response. A degraded daemon is reachable but isn't ready. */
  public boolean awaitHealthy(Duration timeout) {
    return await(timeout, status -> status >= 200 && status < 300);
  }

  private boolean await(Duration timeout, IntPredicate ready) {
    long deadline = System.nanoTime() + timeout.toNanos();

    for (long remaining = deadline - System.nanoTime(); remaining > 0; remaining = deadline - System.nanoTime()) {
      try {
        int status = transport.probe(PIERIA_HEALTH_PATH, Duration.ofNanos(Math.min(remaining, TIMEOUT.toNanos())));
        if (ready.test(status)) {
          return true;
        }
      } catch (DaemonUnavailableException | DaemonTimeoutException ignored) {
        // The daemon may still be starting.
      }
      try {
        long untilDeadline = deadline - System.nanoTime();
        if (untilDeadline > 0) {
          Thread.sleep(Duration.ofNanos(Math.min(untilDeadline, Duration.ofMillis(500).toNanos())));
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new DaemonInterruptedException(e);
      }
    }

    return false;
  }
}
