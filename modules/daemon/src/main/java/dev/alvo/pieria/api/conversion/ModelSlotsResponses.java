package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.api.response.ProviderTestResponse;
import dev.alvo.pieria.api.response.SlotsResponse;
import dev.alvo.pieria.model.ProviderProbeService.TierResult;
import dev.alvo.pieria.model.slots.ModelAssignment;
import dev.alvo.pieria.model.slots.ModelSlotsService.AssignedModel;
import dev.alvo.pieria.model.slots.ModelSlotsService.ProviderOverview;
import dev.alvo.pieria.model.slots.ModelSlotsService.SlotOverview;
import dev.alvo.pieria.model.slots.ProviderConnection;

/**
 * Maps providers and slots to their wire shapes. A provider's key is reduced to {@code hasApiKey};
 * a slot names its providers and never their URLs.
 */
public final class ModelSlotsResponses {

  private ModelSlotsResponses() {
  }

  public static ProviderResponse provider(ProviderOverview overview) {
    ProviderConnection p = overview.provider();
    return new ProviderResponse(p.id(), p.name(), p.dialect().wire(), p.baseUrl(),
      p.apiKey() != null && !p.apiKey().isBlank(), p.apiVersion(), p.maxConcurrentCalls(), overview.usedBy());
  }

  public static SlotsResponse.SlotView slot(SlotOverview slot) {
    return new SlotsResponse.SlotView(slot.slot().wire(), assignment(slot.primary()), assignment(slot.fallback()),
      assignment(slot.pendingPrimary()), assignment(slot.pendingFallback()), slot.serving().wire(), slot.since(),
      slot.cooldownUntil(), slot.lastSwitchReason());
  }

  public static ProviderTestResponse.Tier tier(TierResult r) {
    return new ProviderTestResponse.Tier(r.tier(), r.model(), r.reachable(), r.latencyMs(), r.errorKind(), r.error(),
      r.embeddingDimensions(), r.dimensionMatches());
  }

  private static SlotsResponse.AssignmentView assignment(AssignedModel model) {
    if (model == null) {
      return null;
    }
    ModelAssignment a = model.assignment();
    return new SlotsResponse.AssignmentView(a.providerId(), model.providerName(), a.model(), a.disabledEffort(),
      a.enabledEffort(), a.inputPricePerMillion(), a.outputPricePerMillion(), a.embeddingDimension());
  }
}
