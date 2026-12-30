package dev.alvo.pieria.evaluation.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * A deterministic OpenAI-compatible provider on the loopback. An embedding is a hashed bag of word stems, so related
 * texts are near each other and the same text always gives the same vector. Chat answers with an empty list, except that a
 * trace batch gets the recipes set for it: context makes no chat call, and nothing else in the suite may depend on one.
 */
final class StubModelServer implements AutoCloseable {
  /** Part of the frozen settings: change it whenever the vectors change. */
  static final String NAME = "stub-stems-v1";
  /** The dimension of the daemon's default embedding model. */
  private static final int DIMENSION = 1024;
  private static final int STEM = 5;
  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");

  private final ObjectMapper json = new ObjectMapper();
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final HttpServer server;
  private volatile String recipes = "[]";

  StubModelServer() {
    try {
      server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    server.setExecutor(executor);
    server.createContext("/", this::answer);
    server.start();
  }

  /** What the model answers about the next trace batches, as JSON. */
  void recipes(String answer) {
    recipes = answer;
  }

  String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void answer(HttpExchange exchange) throws IOException {
    try (exchange) {
      JsonNode request = json.readTree(exchange.getRequestBody().readAllBytes());
      Object body = switch (exchange.getRequestURI().getPath()) {
        case "/v1/models" -> Map.of("object", "list", "data", List.of());
        case "/v1/embeddings" -> embeddings(request);
        case "/v1/chat/completions" -> Map.of("id", "stub", "object", "chat.completion", "created", 0, "model", model(request),
          "usage", usage(), "choices", List.of(Map.of("index", 0, "finish_reason", "stop",
            "message", Map.of("role", "assistant", "content",
              request.path("messages").toString().contains("ordered log of tool calls") ? recipes : "[]"))));
        default -> null;
      };
      byte[] bytes = body == null ? new byte[0] : json.writeValueAsBytes(body);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length == 0 ? -1 : bytes.length);
      exchange.getResponseBody().write(bytes);
    }
  }

  private Map<String, Object> embeddings(JsonNode request) {
    List<String> inputs = new ArrayList<>();
    JsonNode input = request.path("input");
    if (input.isArray()) input.forEach(item -> inputs.add(item.asText()));
    else inputs.add(input.asText());
    List<Object> data = new ArrayList<>();
    for (int i = 0; i < inputs.size(); i++) {
      data.add(Map.of("object", "embedding", "index", i, "embedding", embed(inputs.get(i))));
    }
    return Map.of("object", "list", "model", model(request), "usage", usage(), "data", data);
  }

  static float[] embed(String text) {
    float[] vector = new float[DIMENSION];
    // Never the zero vector, which has no direction, and never quite the same for two texts: the daemon would break the
    // tie by ids that differ in every run.
    vector[0] = 0.01f + Math.floorMod(text.hashCode(), 9973) / 99730f;
    WORD.matcher(text.toLowerCase(Locale.ROOT)).results().map(match -> match.group()).filter(word -> word.length() > 2)
      .map(word -> word.substring(0, Math.min(STEM, word.length())))
      .forEach(stem -> vector[Math.floorMod(stem.hashCode() * 31, DIMENSION - 1) + 1]++);
    double norm = 0;
    for (float value : vector) norm += value * value;
    for (int i = 0; i < DIMENSION; i++) vector[i] /= (float) Math.sqrt(norm);
    return vector;
  }

  private static String model(JsonNode request) {
    return request.path("model").asText("stub");
  }

  private static Map<String, Integer> usage() {
    return Map.of("prompt_tokens", 1, "completion_tokens", 1, "total_tokens", 2);
  }

  @Override
  public void close() {
    server.stop(0);
    executor.close();
  }
}
