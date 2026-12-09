package dev.alvo.pieria.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A drop whose files each fit but together pass the request limit, over a real HTTP connection. The
 * limit is lowered so the refused body stays small enough for the container to read past it.
 */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = "spring.servlet.multipart.max-request-size=1MB")
class DocumentUploadRequestLimitTests {
  private static final String BOUNDARY = "pieriaBoundary";

  @LocalServerPort int port;
  @Autowired ObjectMapper json;

  private final HttpClient client = HttpClient.newHttpClient();

  private static void part(ByteArrayOutputStream out, String fileName, byte[] bytes) throws Exception {
    out.write(("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName
      + "\"\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    out.write(bytes);
    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void filesThatTogetherPassTheRequestLimitGet413SayingSo() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    part(out, "a.md", new byte[600 * 1024]);
    part(out, "b.md", new byte[600 * 1024]);
    out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));

    HttpResponse<String> response = client.send(
      HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/profiles/request-limit/documents"))
        .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
        .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build(),
      HttpResponse.BodyHandlers.ofString());

    assertThat(response.statusCode()).isEqualTo(413);
    JsonNode body = json.readTree(response.body());
    assertThat(body.get("error").asText()).isEqualTo("too_large");
    assertThat(body.get("message").asText())
      .isEqualTo("The upload is larger than 1 MB in total — add fewer files at a time");
  }
}
