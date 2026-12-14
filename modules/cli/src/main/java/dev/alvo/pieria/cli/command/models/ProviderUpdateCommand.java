package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Changes a saved provider; options left out keep their saved values. Without {@code --api-key-stdin}
 * the key is sent blank: the daemon keeps the stored key only while the base URL is unchanged and
 * otherwise answers that a key is required.
 */
@Command(name = "update", description = "Change a model provider.", mixinStandardHelpOptions = true)
public final class ProviderUpdateCommand extends AbstractModelsCommand {

  @Parameters(index = "0", paramLabel = "<name>", description = "Provider name.")
  String name;

  @Option(names = "--name", description = "Rename the provider.")
  String newName;

  @Option(names = "--dialect", description = "openai or azure.")
  String dialect;

  @Option(names = "--base-url", description = "Provider base URL.")
  String baseUrl;

  @Option(names = "--api-key-stdin", description = "Read the API key from the first line of standard input.")
  boolean apiKeyStdin;

  @Option(names = "--api-version", description = "Azure API version.")
  String apiVersion;

  @Option(names = "--max-concurrent", paramLabel = "<n>", description = "Most structured calls at once.")
  Integer maxConcurrent;

  @Override
  protected int run(ModelsClient client) {
    ProviderResponse current = provider(client, name);
    String key = apiKeyStdin ? readKeyFromStdin() : "";
    ProviderResponse saved = client.updateProvider(current.id(), new ProviderRequest(
      newName != null ? newName : current.name(),
      dialect != null ? dialect : current.dialect(),
      baseUrl != null ? baseUrl : current.baseUrl(),
      key,
      apiVersion != null ? apiVersion : current.apiVersion(),
      maxConcurrent != null ? maxConcurrent : current.maxConcurrentCalls()));
    log.info("Updated provider {} ({}), key: {}.", saved.name(), saved.baseUrl(), saved.hasApiKey() ? "saved" : "none");
    return 0;
  }
}
