package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.request.ModelTestRequest;
import dev.alvo.pieria.api.response.ModelTestResponse;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/** Tries one model on a saved provider with one minimal call. */
@Command(name = "test", description = "Try a model on a saved provider with one call.", mixinStandardHelpOptions = true)
public final class ModelsTestCommand extends AbstractModelsCommand {

  @Parameters(index = "0", paramLabel = "<provider>", description = "Provider name.")
  String providerName;

  @Parameters(index = "1", paramLabel = "<slot>", description = "small, big or embedding.")
  String slot;

  @Parameters(index = "2", paramLabel = "<model>", description = "Model name.")
  String model;

  @Override
  protected int run(ModelsClient client) {
    ModelRefs.slot(slot);
    String id = provider(client, providerName).id();
    ModelTestResponse result = client.test(new ModelTestRequest(id, null, slot, model));
    if (!result.reachable()) {
      log.error("{}/{} failed ({}): {}", providerName, model, result.errorKind(), result.error());
      return 1;
    }
    log.info("{}/{} answered in {} ms.", providerName, model, result.latencyMs());
    if (result.embeddingDimensions() != null) {
      log.info("Vector width {}{}.", result.embeddingDimensions(),
        Boolean.FALSE.equals(result.dimensionMatches()) ? " (does not match the running index)" : "");
    }
    return 0;
  }
}
