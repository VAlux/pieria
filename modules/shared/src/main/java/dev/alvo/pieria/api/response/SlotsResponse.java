package dev.alvo.pieria.api.response;

import java.time.Instant;
import java.util.List;

/**
 * The three model slots, in the order {@code small}, {@code big}, {@code embedding}. It names
 * providers, never their URLs or keys.
 */
public record SlotsResponse(List<SlotView> slots) {

  /**
   * One slot: what it runs, what waits for the next restart, and which member is serving.
   *
   * @param slot             {@code small}, {@code big} or {@code embedding}
   * @param fallback         {@code null} when the slot has none
   * @param pendingPrimary   an embedding primary saved for the next restart, else {@code null}
   * @param pendingFallback  an embedding fallback saved for the next restart, else {@code null}
   * @param serving          {@code primary} or {@code fallback}; {@code fallback} only while its
   *                         cooldown lasts, since after it the next call tries the primary again
   * @param since            when the serving member took over
   * @param cooldownUntil    when the slot tries its primary again; {@code null} on the primary
   * @param lastSwitchReason why the slot last moved to its fallback; kept after it returns
   */
  public record SlotView(String slot, AssignmentView primary, AssignmentView fallback, AssignmentView pendingPrimary,
                         AssignmentView pendingFallback, String serving, Instant since, Instant cooldownUntil,
                         String lastSwitchReason) {
  }

  /**
   * One assigned model. {@code embeddingDimension} is the recorded vector width, set only for the
   * {@code embedding} slot.
   */
  public record AssignmentView(String providerId, String providerName, String model, String disabledEffort,
                               String enabledEffort, double inputPricePerMillion, double outputPricePerMillion,
                               Integer embeddingDimension) {
  }
}
