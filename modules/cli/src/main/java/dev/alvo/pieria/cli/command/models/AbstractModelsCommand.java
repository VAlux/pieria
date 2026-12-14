package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.ModelsClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.client.exception.DaemonConflictException;
import dev.alvo.pieria.client.exception.DaemonHttpException;
import dev.alvo.pieria.client.exception.DaemonNotFoundException;
import dev.alvo.pieria.client.exception.DaemonUnavailableException;
import picocli.CommandLine.Option;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Shared plumbing for the {@code pieria models} commands. Exit codes: {@code 0} ok, {@code 1} the
 * daemon refused or the call failed, {@code 2} bad arguments, {@code 3} daemon unreachable,
 * {@code 4} not found. API keys are never printed.
 */
abstract class AbstractModelsCommand implements Callable<Integer> {

  protected final Logger log = new Logger();

  @Option(names = "--daemon-url", description = "Daemon base URL (default: $PIERIA_DAEMON_URL or http://127.0.0.1:8077).")
  String daemonUrl;

  protected abstract int run(ModelsClient client);

  @Override
  public final Integer call() {
    String url = DaemonUrls.resolve(daemonUrl);
    try {
      return run(new ModelsClient(url, BuildInfo.clientIdentity()));
    } catch (DaemonUnavailableException e) {
      log.error("Pieria daemon is not reachable at {}.", url);
      log.error("Start it with 'docker compose up -d'.");
      return 3;
    } catch (DaemonNotFoundException e) {
      log.error(message(e, "Not found."));
      return 4;
    } catch (DaemonConflictException e) {
      log.error(message(e, "Conflict."));
      List<String> slots = slotsOf(e.body());
      if (!slots.isEmpty()) {
        log.error("Still used by: {}. Point those slots elsewhere first.", String.join(", ", slots));
      }
      return 1;
    } catch (DaemonHttpException e) {
      log.error(message(e, "The daemon refused the request (HTTP " + e.status() + ")."));
      return 1;
    } catch (DaemonClientException e) {
      log.error(e.getMessage());
      return 1;
    } catch (IllegalArgumentException e) {
      log.error(e.getMessage());
      return 2;
    }
  }

  protected static ProviderResponse provider(ModelsClient client, String name) {
    return client.providers().stream().filter(p -> p.name().equals(name)).findFirst()
      .orElseThrow(() -> new IllegalArgumentException("No provider named '" + name + "'. See 'pieria models list'."));
  }

  /** The first line of standard input, the way a key is piped in; never taken from an argument. */
  protected static String readKeyFromStdin() {
    try {
      BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
      String line = in.readLine();
      if (line == null || line.isBlank()) {
        throw new IllegalArgumentException("--api-key-stdin was given but standard input is empty.");
      }
      return line.strip();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String message(DaemonHttpException e, String fallback) {
    String detail = e.daemonMessage();
    return detail == null || detail.isBlank() ? fallback : detail;
  }

  private static List<String> slotsOf(String body) {
    List<String> slots = new ArrayList<>();
    try {
      JsonNode node = JsonMapper.builder().build().readTree(body).path("slots");
      node.forEach(s -> slots.add(s.asString()));
    } catch (RuntimeException ignored) {
      // A body that is not JSON carries no slot list.
    }
    return slots;
  }
}
