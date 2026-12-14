package dev.alvo.pieria.api.error;

import com.openai.core.http.Headers;
import com.openai.errors.NotFoundException;
import com.openai.errors.UnauthorizedException;
import com.openai.models.ErrorObject;
import dev.alvo.pieria.model.ModelUnavailableException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The 503 {@code model_unavailable} body: a provider's own text reaches it only when it names the
 * model or deployment the user has to fix, never for an auth failure, whose body can echo the key.
 */
class GlobalExceptionHandlerTests {

  private static final Headers NO_HEADERS = Headers.builder().build();
  private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

  private static ErrorObject error(String message, String code) {
    return ErrorObject.builder().message(message).type("invalid_request_error").code(code)
      .param((String) null).build();
  }

  @Test
  void unauthorizedProviderTextNeverReachesTheBody() {
    var unauthorized = UnauthorizedException.builder().headers(NO_HEADERS)
      .error(error("Incorrect API key provided: sk-abc…wxyz. See https://platform.example.com/account", "401"))
      .build();

    var response = handler.handleModelUnavailable(new ModelUnavailableException("model synthesis failed", unauthorized));

    assertThat(response.getStatusCode().value()).isEqualTo(503);
    assertThat(response.getBody().error()).isEqualTo("model_unavailable");
    assertThat(response.getBody().message()).isEqualTo("unauthorized (HTTP 401)")
      .doesNotContain("sk-").doesNotContain("wxyz").doesNotContain("https://");
  }

  @Test
  void notFoundStillNamesTheModel() {
    var notFound = NotFoundException.builder().headers(NO_HEADERS)
      .error(error("The model `gpt-imaginary` does not exist", "404")).build();

    var response = handler.handleModelUnavailable(new ModelUnavailableException("model synthesis failed", notFound));

    assertThat(response.getBody().message()).contains("HTTP 404").contains("gpt-imaginary");
  }
}
