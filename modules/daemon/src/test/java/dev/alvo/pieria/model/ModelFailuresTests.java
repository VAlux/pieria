package dev.alvo.pieria.model;

import com.openai.core.http.Headers;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.NotFoundException;
import com.openai.errors.PermissionDeniedException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import com.openai.models.ErrorObject;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The transient/permanent classification that drives {@link ModelCallRetry}: rate limits, 5xx, and
 * brief connectivity failures are worth retrying; deterministic HTTP rejections and misconfiguration
 * are not.
 */
class ModelFailuresTests {

  private static final Headers NO_HEADERS = Headers.builder().build();

  @Test
  void rateLimitIsTransient() {
    assertThat(ModelFailures.isTransient(RateLimitException.builder().headers(NO_HEADERS).build())).isTrue();
  }

  @Test
  void serverErrorIsTransient() {
    var e = InternalServerException.builder().statusCode(503).headers(NO_HEADERS).build();
    assertThat(ModelFailures.isTransient(e)).isTrue();
  }

  @Test
  void badRequestIsNotTransient() {
    assertThat(ModelFailures.isTransient(BadRequestException.builder().headers(NO_HEADERS).build())).isFalse();
  }

  @Test
  void authFailuresAreNotTransient() {
    assertThat(ModelFailures.isTransient(UnauthorizedException.builder().headers(NO_HEADERS).build())).isFalse();
    assertThat(ModelFailures.isTransient(PermissionDeniedException.builder().headers(NO_HEADERS).build())).isFalse();
  }

  @Test
  void connectivityBlipsAreTransientEvenWhenWrapped() {
    assertThat(ModelFailures.isTransient(new ConnectException("connection refused"))).isTrue();
    assertThat(ModelFailures.isTransient(new SocketTimeoutException("read timed out"))).isTrue();
    assertThat(ModelFailures.isTransient(new RuntimeException("io", new TimeoutException("slow")))).isTrue();
    assertThat(ModelFailures.isTransient(new RuntimeException("wrapper", new ConnectException("refused")))).isTrue();
  }

  @Test
  void unknownHostIsTreatedAsPermanentMisconfiguration() {
    assertThat(ModelFailures.isTransient(new UnknownHostException("no-such-host"))).isFalse();
  }

  @Test
  void genericFailuresAreNotTransient() {
    assertThat(ModelFailures.isTransient(new IllegalArgumentException("bad content"))).isFalse();
    assertThat(ModelFailures.isTransient(null)).isFalse();
  }

  @Test
  void summaryNamesTheKindAndStatusOnly() {
    ErrorObject leaky = ErrorObject.builder()
      .message("Rate limit exceeded. See https://aka.ms/oai/quotaincrease for key sk-leakedkey123")
      .type("rate_limit_exceeded").code("429").param((String) null).build();
    var limited = RateLimitException.builder().headers(NO_HEADERS).error(leaky).build();
    var unauthorized = UnauthorizedException.builder().headers(NO_HEADERS).error(leaky).build();
    var server = InternalServerException.builder().statusCode(503).headers(NO_HEADERS).error(leaky).build();

    assertThat(ModelFailures.describe(limited)).contains("aka.ms");
    assertThat(ModelFailures.summary(limited)).isEqualTo("rate limited (HTTP 429)");
    assertThat(ModelFailures.summary(new RuntimeException("wrapped", unauthorized))).isEqualTo("unauthorized (HTTP 401)");
    assertThat(ModelFailures.summary(server)).isEqualTo("server error (HTTP 503)");
    assertThat(ModelFailures.summary(new SocketTimeoutException("read timed out from https://host"))).isEqualTo("timed out");
    assertThat(ModelFailures.summary(new ConnectException("refused https://host:1"))).isEqualTo("connection failed");
    assertThat(ModelFailures.summary(new IllegalStateException("sk-leakedkey123"))).isEqualTo("model call failed");
  }

  @Test
  void forUserHidesProviderTextExceptWhereItNamesTheModelToFix() {
    ErrorObject leaky = ErrorObject.builder()
      .message("Incorrect API key provided: sk-abc…wxyz. Find it at https://platform.example.com/keys")
      .type("invalid_request_error").code("401").param((String) null).build();
    var unauthorized = UnauthorizedException.builder().headers(NO_HEADERS).error(leaky).build();
    var denied = PermissionDeniedException.builder().headers(NO_HEADERS).error(leaky).build();
    var limited = RateLimitException.builder().headers(NO_HEADERS).error(leaky).build();
    var server = InternalServerException.builder().statusCode(503).headers(NO_HEADERS).error(leaky).build();
    ErrorObject missing = ErrorObject.builder().message("The model `gpt-imaginary` does not exist")
      .type("invalid_request_error").code("404").param((String) null).build();
    var notFound = NotFoundException.builder().headers(NO_HEADERS).error(missing).build();
    var rejected = BadRequestException.builder().headers(NO_HEADERS).error(missing).build();

    assertThat(ModelFailures.forUser(new ModelUnavailableException("model synthesis failed", unauthorized)))
      .isEqualTo("unauthorized (HTTP 401)");
    for (Throwable t : List.of(unauthorized, denied, limited, server, new ConnectException("refused https://host:1"),
      new IllegalStateException("sk-leakedkey123"))) {
      assertThat(ModelFailures.forUser(t)).doesNotContain("sk-").doesNotContain("https://").doesNotContain("wxyz");
    }
    assertThat(ModelFailures.forUser(notFound)).contains("HTTP 404").contains("gpt-imaginary");
    assertThat(ModelFailures.forUser(rejected)).contains("HTTP 400").contains("gpt-imaginary");
    // A message the daemon wrote itself, with no provider failure under it, is kept as written.
    assertThat(ModelFailures.forUser(ModelUnavailableException.extractionModelUnusable("small-model", "nothing ran")))
      .contains("'small-model'");
  }

  @Test
  void retryAfterHttpDateIsMeasuredOnTheGivenClock() {
    Instant now = Instant.parse("2030-01-01T00:00:00Z");
    Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    String at = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(120).atOffset(ZoneOffset.UTC));
    var e = RateLimitException.builder().headers(Headers.builder().put("retry-after", at).build()).build();

    assertThat(ModelFailures.retryAfter(e, clock)).contains(Duration.ofSeconds(120));
  }

  @Test
  void unreachableIsDecidedByTheFailureTypeNotItsWording() {
    assertThat(ModelFailures.isUnreachable(new ConnectException("refused"))).isTrue();
    assertThat(ModelFailures.isUnreachable(new RuntimeException("wrapped", new UnknownHostException("nowhere")))).isTrue();
    assertThat(ModelFailures.isUnreachable(new SocketTimeoutException("slow"))).isTrue();
    assertThat(ModelFailures.isUnreachable(new RuntimeException("io", new TimeoutException("slow")))).isTrue();
    assertThat(ModelFailures.isUnreachable(new IllegalStateException("cannot reach the model provider"))).isFalse();
    assertThat(ModelFailures.isUnreachable(InternalServerException.builder().statusCode(503).headers(NO_HEADERS).build())).isFalse();
    assertThat(ModelFailures.isUnreachable(null)).isFalse();
  }

  @Test
  void retryAfterSeconds() {
    var e = RateLimitException.builder().headers(Headers.builder().put("retry-after", "30").build()).build();
    assertThat(ModelFailures.retryAfter(new RuntimeException("wrapped", e), Clock.systemUTC())).contains(Duration.ofSeconds(30));
  }

  @Test
  void retryAfterGarbageIsEmpty() {
    var garbage = RateLimitException.builder().headers(Headers.builder().put("retry-after", "soon").build()).build();
    assertThat(ModelFailures.retryAfter(garbage, Clock.systemUTC())).isEmpty();
    assertThat(ModelFailures.retryAfter(RateLimitException.builder().headers(NO_HEADERS).build(), Clock.systemUTC())).isEmpty();
    assertThat(ModelFailures.retryAfter(new ConnectException("refused"), Clock.systemUTC())).isEmpty();
    assertThat(ModelFailures.retryAfter(null, Clock.systemUTC())).isEmpty();
  }
}
