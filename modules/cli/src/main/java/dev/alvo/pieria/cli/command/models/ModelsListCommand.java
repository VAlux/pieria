package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.api.response.SlotsResponse;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;

import java.util.List;

/** Lists the saved providers, then each slot with the member that is serving. */
@Command(name = "list", description = "List providers and slots.", mixinStandardHelpOptions = true)
public final class ModelsListCommand extends AbstractModelsCommand {

  @Override
  protected int run(ModelsClient client) {
    List<ProviderResponse> providers = client.providers();
    log.info("Providers:");
    if (providers.isEmpty()) {
      log.info("  none");
    }
    for (ProviderResponse p : providers) {
      log.info("  {}  {}  {}  key: {}  max concurrent: {}{}", p.name(), p.dialect(), p.baseUrl(),
        p.hasApiKey() ? "saved" : "none", p.maxConcurrentCalls(),
        p.usedBy() == null || p.usedBy().isEmpty() ? "" : "  used by: " + String.join(", ", p.usedBy()));
    }
    log.info("");
    log.info("Slots:");
    for (SlotsResponse.SlotView slot : client.slots().slots()) {
      boolean fallbackServing = "fallback".equals(slot.serving());
      log.info("  {}", slot.slot());
      log.info("    primary:  {}{}", describe(slot.primary()), slot.primary() != null && !fallbackServing ? "  [serving]" : "");
      if (slot.fallback() != null) {
        log.info("    fallback: {}{}", describe(slot.fallback()), fallbackServing ? "  [serving]" : "");
      }
      if (slot.pendingPrimary() != null) {
        log.info("    primary:  {}  (pending restart)", describe(slot.pendingPrimary()));
      }
      if (slot.pendingFallback() != null) {
        log.info("    fallback: {}  (pending restart)", describe(slot.pendingFallback()));
      }
      if (fallbackServing && slot.cooldownUntil() != null) {
        log.info("    tries the primary again at {}", slot.cooldownUntil());
      }
      if (slot.lastSwitchReason() != null && !slot.lastSwitchReason().isBlank()) {
        log.info("    last switch: {}", slot.lastSwitchReason());
      }
    }
    return 0;
  }

  private static String describe(SlotsResponse.AssignmentView a) {
    return a == null ? "none" : a.providerName() + "/" + a.model();
  }
}
