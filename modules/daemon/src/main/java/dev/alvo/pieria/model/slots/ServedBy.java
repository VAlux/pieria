package dev.alvo.pieria.model.slots;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Which slot, role, provider and model actually answered a call.
 */
public record ServedBy(Slot slot, SlotRole role, String providerName, String model) {

  public Map<String, String> toPayload() {
    Map<String, String> payload = new LinkedHashMap<>();
    payload.put("slot", slot.wire());
    payload.put("role", role.wire());
    payload.put("provider", providerName);
    payload.put("model", model);
    return payload;
  }
}
