package dev.alvo.pieria.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.api.response.SleepStartResponse;
import dev.alvo.pieria.api.response.SleepStatusResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SleepClientTests {
  private HttpServer server;
  private SleepClient sleep;
  private final List<String> requests = new ArrayList<>();
  private volatile int startStatus = 202;
  private volatile String startBody = "{\"taskId\":\"t1\",\"alreadyRunning\":false}";

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
    sleep = new SleepClient("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void startPostsToTheAsyncEndpointWithTheLimitAndEncodesTheProfile() {
    SleepStartResponse started = sleep.start("a profile", 25);

    assertThat(started).isEqualTo(new SleepStartResponse("t1", false));
    assertThat(requests).containsExactly("POST /v1/profiles/a%20profile/sleep/async?limit=25");
  }

  @Test
  void startOmitsTheLimitWhenNull() {
    sleep.start("p", null);

    assertThat(requests).containsExactly("POST /v1/profiles/p/sleep/async");
  }

  @Test
  void startReturnsTheRunningTaskOnConflict() {
    startStatus = 409;
    startBody = "{\"taskId\":\"t9\",\"alreadyRunning\":true}";

    assertThat(sleep.start("p", null)).isEqualTo(new SleepStartResponse("t9", true));
  }

  @Test
  void statusParsesTheProfilesSleepState() {
    SleepStatusResponse status = sleep.status("p");

    assertThat(status.neverSlept()).isEqualTo(5);
    assertThat(status.notDueReason()).isEqualTo("auto-off");
    assertThat(status.lastRun().state()).isEqualTo("succeeded");
    assertThat(requests).containsExactly("GET /v1/profiles/p/sleep");
  }

  private void handle(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    String query = exchange.getRequestURI().getRawQuery();
    requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getRawPath()
      + (query == null ? "" : "?" + query));
    boolean post = exchange.getRequestMethod().equals("POST");
    int status = post ? startStatus : 200;
    String body = post ? startBody
      : "{\"neverSlept\":5,\"neverSleptCounted\":5,\"autoEnabled\":false,\"budget\":200,\"due\":false,"
      + "\"notDueReason\":\"auto-off\",\"lastRun\":{\"id\":\"r1\",\"state\":\"succeeded\",\"memoriesSlept\":2}}";
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
