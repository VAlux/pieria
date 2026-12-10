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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Uploads over a real HTTP connection, where the servlet container's own limits apply. */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DocumentUploadLimitTests {
  private static final String BOUNDARY = "pieriaBoundary";

  @LocalServerPort int port;
  @Autowired ObjectMapper json;

  private final HttpClient client = HttpClient.newHttpClient();

  private static void part(ByteArrayOutputStream out, String name, String fileName, byte[] bytes) throws Exception {
    String head = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + name + "\""
      + (fileName == null ? "" : "; filename=\"" + fileName + "\"") + "\r\n\r\n";
    out.write(head.getBytes(StandardCharsets.UTF_8));
    out.write(bytes);
    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
  }

  private HttpResponse<String> post(String profile, byte[] body) throws Exception {
    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/profiles/" + profile + "/documents"))
      .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
      .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private String profile() throws Exception {
    String name = "limits-" + UUID.randomUUID();
    HttpResponse<String> seeded = client.send(
      HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/profiles/" + name + "/memories"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString("{\"type\":\"fact\",\"content\":\"seed\"}")).build(),
      HttpResponse.BodyHandlers.ofString());
    assertThat(seeded.statusCode()).isEqualTo(201);
    return name;
  }

  private byte[] drop(int files, boolean withDates) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (int i = 0; i < files; i++) {
      part(out, "file", "n" + i + ".md", ("# Note " + i + "\nbody " + UUID.randomUUID() + "\n").getBytes(StandardCharsets.UTF_8));
      if (withDates) {
        part(out, "lastModified", null, "1700000000000".getBytes(StandardCharsets.UTF_8));
      }
    }
    part(out, "own", null, "false".getBytes(StandardCharsets.UTF_8));
    out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
    return out.toByteArray();
  }

  @Test
  void aDropOfTwentyFiveFilesWithDatesIsAccepted() throws Exception {
    HttpResponse<String> response = post(profile(), drop(25, true));

    assertThat(response.statusCode()).isEqualTo(202);
    assertThat(json.readTree(response.body())).hasSize(25);
  }

  @Test
  void aDropOfOneHundredFilesWithDatesIsAccepted() throws Exception {
    assertThat(post(profile(), drop(100, true)).statusCode()).isEqualTo(202);
  }

  @Test
  void moreThanOneHundredFilesGivesTooManyFiles() throws Exception {
    for (boolean withDates : new boolean[] {true, false}) {
      HttpResponse<String> response = post(profile(), drop(101, withDates));

      assertThat(response.statusCode()).isEqualTo(413);
      JsonNode body = json.readTree(response.body());
      assertThat(body.get("error").asText()).isEqualTo("too_many_files");
      assertThat(body.get("message").asText()).contains("at most 100");
    }
  }

  @Test
  void aRealUploadOverTheLimitGets413JsonSayingTwentyFiveMb() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    part(out, "file", "big.md", new byte[26 * 1024 * 1024]);
    out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));

    HttpResponse<String> response = post(profile(), out.toByteArray());

    assertThat(response.statusCode()).isEqualTo(413);
    JsonNode body = json.readTree(response.body());
    assertThat(body.get("error").asText()).isEqualTo("too_large");
    assertThat(body.get("message").asText()).isEqualTo("big.md is larger than the 25 MB limit");
  }
}
