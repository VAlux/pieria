package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/** Saves a provider. The key is read from standard input, never from an argument, so it stays out of shell history. */
@Command(name = "add", description = "Add a model provider.", mixinStandardHelpOptions = true)
public final class ProviderAddCommand extends AbstractModelsCommand {

  @Option(names = "--name", required = true, description = "Name to refer to the provider by.")
  String name;

  @Option(names = "--dialect", required = true, description = "openai (any OpenAI-compatible endpoint) or azure.")
  String dialect;

  @Option(names = "--base-url", required = true, description = "Provider base URL.")
  String baseUrl;

  @Option(names = "--api-key-stdin", description = "Read the API key from the first line of standard input.")
  boolean apiKeyStdin;

  @Option(names = "--api-version", description = "Azure API version.")
  String apiVersion;

  @Option(names = "--max-concurrent", paramLabel = "<n>", description = "Most structured calls at once.")
  Integer maxConcurrent;

  @Override
  protected int run(ModelsClient client) {
    String key = apiKeyStdin ? readKeyFromStdin() : null;
    ProviderResponse saved = client.addProvider(new ProviderRequest(name, dialect, baseUrl, key, apiVersion, maxConcurrent));
    log.info("Added provider {} ({}), key: {}.", saved.name(), saved.baseUrl(), saved.hasApiKey() ? "saved" : "none");
    return 0;
  }
}
