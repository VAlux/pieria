package dev.alvo.pieria.cli.command;

import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.cli.PieriaCli;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises {@code pieria profile stats} against a tiny in-process HTTP server standing in for the
 * daemon. Network-free (loopback only).
 */
class ProfileStatsCommandTests {

  private HttpServer server;
  private String baseUrl;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  void profileStatsPrintsPerModelBreakdown() {
    server.createContext("/v1/profiles", exchange -> {
      byte[] body = ("""
        {"name":"alpha","totalActive":3,"byType":{},"superseded":0,"sessions":1,\
        "impact":{"recalls":0,"tokensSaved":0,"tokensIngested":0,"tokensStored":0,"contextWindowTokens":0,"pricePerMillionTokens":0.0},\
        "spend":{"tiers":[{"tier":"synthesis","calls":3,"promptTokens":3000,"completionTokens":300,\
        "costUsd":6.0,"models":[\
        {"role":"primary","provider":"main","model":"big-a","calls":2,"promptTokens":2000,\
        "completionTokens":200,"costUsd":4.0},\
        {"role":"fallback","provider":"backup","model":"big-b","calls":1,"promptTokens":1000,\
        "completionTokens":100,"costUsd":2.0}]}],\
        "totalPromptTokens":3000,"totalCompletionTokens":300,"totalCostUsd":6.0,"costAvailable":true}}""")
        .getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();

    String stdout = run("profile", "stats", "alpha", "--daemon-url", baseUrl);

    assertThat(stdout)
      .contains("synthesis")
      .contains("primary main/big-a")
      .contains("fallback backup/big-b")
      .contains("$4.0000")
      .contains("$2.0000")
      .contains("$6.00");
  }

  private String run(String... args) {
    PrintStream originalOut = System.out;
    PrintStream originalErr = System.err;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(out));
      System.setErr(new PrintStream(new ByteArrayOutputStream()));
      new CommandLine(new PieriaCli()).execute(args);
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }
    return out.toString(StandardCharsets.UTF_8);
  }
}
