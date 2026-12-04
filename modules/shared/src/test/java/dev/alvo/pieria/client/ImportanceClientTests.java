package dev.alvo.pieria.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.api.response.AssessmentStatusResponse;
import dev.alvo.pieria.api.response.NowResponse;
import dev.alvo.pieria.api.response.ReassessResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ImportanceClientTests {
  private HttpServer server;
  private ImportanceClient importance;
  private final List<String> requests = new ArrayList<>();

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
    importance = new ImportanceClient("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void nowSendsEveryGivenParameterAndEncodesTheProfile() {
    NowResponse now = importance.now("a profile", "2026-10-01T23:59:59+02:00", 2, 5, "c1");

    assertThat(now.groups()).hasSize(1);
    assertThat(requests).hasSize(1);
    String request = requests.getFirst();
    assertThat(request).startsWith("GET /v1/profiles/a%20profile/now?");
    assertThat(request).contains("asOf=2026-10-01T23%3A59%3A59%2B02%3A00")
      .contains("group=2").contains("limit=5").contains("cursor=c1");
  }

  @Test
  void nowOmitsNullParameters() {
    importance.now("p", null, null, null, null);

    assertThat(requests).containsExactly("GET /v1/profiles/p/now");
  }

  @Test
  void statusReadsTheAssessmentStatus() {
    AssessmentStatusResponse status = importance.status("p");

    assertThat(status).isEqualTo(new AssessmentStatusResponse(3, 1, 10, "2026-12-03T10:00:00Z", null));
    assertThat(requests).containsExactly("GET /v1/profiles/p/assessment/status");
  }

  @Test
  void reassessPostsAndReturnsTheAcceptedBody() {
    ReassessResponse response = importance.reassess("p");

    assertThat(response).isEqualTo(new ReassessResponse("t1", false, 7));
    assertThat(requests).containsExactly("POST /v1/profiles/p/assessment/reassess");
  }

  private void handle(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    String query = exchange.getRequestURI().getRawQuery();
    String path = exchange.getRequestURI().getRawPath();
    requests.add(exchange.getRequestMethod() + " " + path + (query == null ? "" : "?" + query));
    int status = 200;
    String body;
    if (path.endsWith("/reassess")) {
      status = 202;
      body = "{\"taskId\":\"t1\",\"alreadyRunning\":false,\"requeued\":7}";
    } else if (path.endsWith("/status")) {
      body = "{\"queued\":3,\"failed\":1,\"assessable\":10,\"lastAssessedAt\":\"2026-12-03T10:00:00Z\","
        + "\"runningTaskId\":null}";
    } else {
      body = "{\"asOf\":\"2026-12-03T10:00:00Z\",\"multiSpace\":false,\"waiting\":0,\"failed\":0,"
        + "\"groups\":[{\"group\":2,\"title\":\"Important, not urgent\",\"count\":0,\"items\":[],"
        + "\"nextCursor\":null}]}";
    }
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
