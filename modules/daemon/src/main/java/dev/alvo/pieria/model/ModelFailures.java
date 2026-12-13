package dev.alvo.pieria.model;

import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

/**
 * Turns a model-call failure into a short, human-readable, <em>sanitized</em> reason suitable for
 * logs, API error bodies, and the CLI. The point is diagnosability: a bare "model provider
 * unavailable" hides whether the provider was unreachable, the deployment name was wrong, or the
 * API key lacked access — three very different fixes.
 *
 * <p>Sanitization: HTTP failures echo the status code and the provider's own message (which carries
 * the offending model/deployment name — the user's own config, not a secret). Connection failures
 * are described generically without the host, since {@code ConnectException} messages embed it. The
 * API key lives only in request headers and never appears in these messages.
 */
public final class ModelFailures {

  /**
   * Max length of the provider's echoed message, collapsed to a single line.
   */
  private static final int MAX_DETAIL = 200;

  private ModelFailures() {
  }

  /**
   * A short sanitized reason for {@code t} (or its cause chain).
   */
  public static String describe(Throwable t) {
    OpenAIServiceException http = find(t, OpenAIServiceException.class);
    if (http != null) {
      int code = http.statusCode();
      String hint = switch (code) {
        case 401, 403 -> "authentication or access denied — check the API key and that it can access this deployment";
        case 404 -> "model or deployment not found — check the model/deployment name";
        case 429 -> "rate limited by the model provider";
        case 400 -> "the model provider rejected the request";
        default -> code >= 500 ? "the model provider returned a server error" : "the model provider returned an error";
      };
      String detail = trim(http.getMessage());
      return "HTTP " + code + ": " + hint + (detail.isBlank() ? "" : " (" + detail + ")");
    }
    if (find(t, OpenAIIoException.class) != null
      || find(t, ConnectException.class) != null
      || find(t, UnknownHostException.class) != null) {
      return "cannot reach the model provider (connection failed or timed out) — is it running and is the base URL correct?";
    }
    String message = t == null ? null : t.getMessage();
    return (message == null || message.isBlank()) ? "model call failed" : "model call failed: " + trim(message);
  }

  /**
   * The kind of failure {@code t} (or its cause chain) is, with the HTTP status when there is one,
   * and never the provider's own text: error bodies can carry URLs and echoes of the key. For state
   * that outlives the call and reaches API responses, such as a slot's switch reason. Examples:
   * {@code rate limited (HTTP 429)}, {@code server error (HTTP 503)}, {@code timed out},
   * {@code connection failed}.
   */
  public static String summary(Throwable t) {
    OpenAIServiceException http = find(t, OpenAIServiceException.class);
    if (http != null) {
      int code = http.statusCode();
      String kind = switch (code) {
        case 400, 422 -> "request rejected";
        case 401 -> "unauthorized";
        case 403 -> "access denied";
        case 404 -> "not found";
        case 408 -> "timed out";
        case 429 -> "rate limited";
        default -> code >= 500 ? "server error" : "error";
      };
      return kind + " (HTTP " + code + ")";
    }
    if (find(t, SocketTimeoutException.class) != null || find(t, TimeoutException.class) != null
      || find(t, HttpTimeoutException.class) != null) {
      return "timed out";
    }
    if (find(t, OpenAIIoException.class) != null || find(t, ConnectException.class) != null
      || find(t, UnknownHostException.class) != null) {
      return "connection failed";
    }
    return "model call failed";
  }

  /**
   * Whether {@code t} (or its cause chain) is a <em>transient</em> model-call failure — one where an
   * identical retry has a real chance of succeeding: the provider rate-limited us (429), asked us to
   * back off (408 Request Timeout), returned a server error (5xx), or was momentarily unreachable
   * (connection refused / socket or client timeout, e.g. the provider restarting mid-onboard).
   *
   * <p>Deterministic failures are deliberately <em>not</em> transient: a 400/422 (the provider
   * rejected this specific request — a "poison" chunk), 401/403 (auth), and 404 (wrong model name)
   * will fail identically on every retry, so retrying only wastes time and delays the real error.
   * An {@link UnknownHostException} is treated as a (permanent) misconfiguration, not a blip.
   */
  public static boolean isTransient(Throwable t) {
    OpenAIServiceException http = find(t, OpenAIServiceException.class);
    if (http != null) {
      int code = http.statusCode();
      return code == 429 || code == 408 || code >= 500;
    }
    return find(t, OpenAIIoException.class) != null
      || find(t, ConnectException.class) != null
      || find(t, SocketTimeoutException.class) != null
      || find(t, TimeoutException.class) != null;
  }

  /**
   * How long the provider asked us to wait, from the {@code retry-after} header of the first HTTP
   * failure in {@code t}'s cause chain: integer seconds, or an RFC 1123 date measured against now (a
   * date already past is zero). Empty when there is no HTTP failure, no header, or the value is
   * neither form.
   */
  public static Optional<Duration> retryAfter(Throwable t) {
    OpenAIServiceException http = find(t, OpenAIServiceException.class);
    if (http == null) {
      return Optional.empty();
    }
    return http.headers().values("retry-after").stream()
      .findFirst()
      .flatMap(ModelFailures::parseRetryAfter);
  }

  private static Optional<Duration> parseRetryAfter(String raw) {
    String value = raw.strip();
    if (value.matches("\\d+")) {
      try {
        return Optional.of(Duration.ofSeconds(Long.parseLong(value)));
      } catch (NumberFormatException e) {
        return Optional.empty();
      }
    }
    try {
      Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
      Duration wait = Duration.between(Instant.now(), at);
      return Optional.of(wait.isNegative() ? Duration.ZERO : wait);
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }

  /**
   * First throwable of {@code type} in the cause chain, or {@code null}.
   */
  private static <T extends Throwable> T find(Throwable t, Class<T> type) {
    for (Throwable c = t; c != null && c != c.getCause(); c = c.getCause()) {
      if (type.isInstance(c)) {
        return type.cast(c);
      }
    }
    return null;
  }

  private static String trim(String message) {
    if (message == null) {
      return "";
    }
    String oneLine = message.strip().replaceAll("\\s+", " ");
    return oneLine.length() <= MAX_DETAIL ? oneLine : oneLine.substring(0, MAX_DETAIL - 1) + "…";
  }
}
