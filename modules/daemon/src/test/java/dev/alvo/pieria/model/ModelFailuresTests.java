package dev.alvo.pieria.model;

import com.openai.core.http.Headers;
import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.PermissionDeniedException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import com.openai.models.ErrorObject;
import org.junit.jupiter.api.Test;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
  void retryAfterSeconds() {
    var e = RateLimitException.builder().headers(Headers.builder().put("retry-after", "30").build()).build();
    assertThat(ModelFailures.retryAfter(new RuntimeException("wrapped", e))).contains(Duration.ofSeconds(30));
  }

  @Test
  void retryAfterHttpDate() {
    String at = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.now().plusSeconds(120).atOffset(ZoneOffset.UTC));
    var e = RateLimitException.builder().headers(Headers.builder().put("retry-after", at).build()).build();

    assertThat(ModelFailures.retryAfter(e)).hasValueSatisfying(wait ->
      assertThat(wait).isBetween(Duration.ofSeconds(100), Duration.ofSeconds(120)));
  }

  @Test
  void retryAfterGarbageIsEmpty() {
    var garbage = RateLimitException.builder().headers(Headers.builder().put("retry-after", "soon").build()).build();
    assertThat(ModelFailures.retryAfter(garbage)).isEmpty();
    assertThat(ModelFailures.retryAfter(RateLimitException.builder().headers(NO_HEADERS).build())).isEmpty();
    assertThat(ModelFailures.retryAfter(new ConnectException("refused"))).isEmpty();
    assertThat(ModelFailures.retryAfter(null)).isEmpty();
  }
}
