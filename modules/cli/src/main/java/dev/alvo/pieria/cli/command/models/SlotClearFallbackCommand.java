package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.request.SlotUpdateRequest;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/** Removes a slot's fallback. */
@Command(name = "clear-fallback", description = "Remove the fallback of a slot.", mixinStandardHelpOptions = true)
public final class SlotClearFallbackCommand extends AbstractModelsCommand {

  @Parameters(index = "0", paramLabel = "<slot>", description = "small, big or embedding.")
  String slot;

  @Override
  protected int run(ModelsClient client) {
    client.setSlot(ModelRefs.slot(slot), new SlotUpdateRequest(null, null, Boolean.TRUE, null));
    log.info("Cleared the fallback of slot {}.", slot);
    return 0;
  }
}
