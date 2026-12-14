package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/** Deletes a provider no slot uses. */
@Command(name = "remove", description = "Remove a model provider.", mixinStandardHelpOptions = true)
public final class ProviderRemoveCommand extends AbstractModelsCommand {

  @Parameters(index = "0", paramLabel = "<name>", description = "Provider name.")
  String name;

  @Override
  protected int run(ModelsClient client) {
    ProviderResponse current = provider(client, name);
    client.removeProvider(current.id());
    log.info("Removed provider {}.", name);
    return 0;
  }
}
