package dev.alvo.pieria.api.controller;

import dev.alvo.pieria.api.conversion.ModelSlotsResponses;
import dev.alvo.pieria.api.request.ModelTestRequest;
import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.api.request.SlotAssignmentRequest;
import dev.alvo.pieria.api.request.SlotUpdateRequest;
import dev.alvo.pieria.api.response.ModelTestResponse;
import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.api.response.SlotUpdateResponse;
import dev.alvo.pieria.api.response.SlotsResponse;
import dev.alvo.pieria.model.slots.ModelSlotsService;
import dev.alvo.pieria.model.slots.ModelSlotsService.AssignmentDraft;
import dev.alvo.pieria.model.slots.ModelSlotsService.ProviderDraft;
import dev.alvo.pieria.model.slots.ModelSlotsService.SlotChange;
import dev.alvo.pieria.model.slots.ProviderInUseException;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotValidationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Daemon-wide model providers and slots: list, create, update and delete providers, list the models a
 * provider reports, read and set the three slots, and test a model with one call. API keys are
 * write-only and never returned.
 */
@RestController
@RequestMapping("/v1/models")
public class ModelSlotsController {

  private final ModelSlotsService models;

  public ModelSlotsController(ModelSlotsService models) {
    this.models = models;
  }

  @GetMapping("/providers")
  public List<ProviderResponse> providers() {
    return models.providers().stream().map(ModelSlotsResponses::provider).toList();
  }

  @PostMapping("/providers")
  @ResponseStatus(HttpStatus.CREATED)
  public ProviderResponse createProvider(@RequestBody ProviderRequest request) {
    return ModelSlotsResponses.provider(models.createProvider(draft(request)));
  }

  @PutMapping("/providers/{id}")
  public ProviderResponse updateProvider(@PathVariable String id, @RequestBody ProviderRequest request) {
    return ModelSlotsResponses.provider(models.updateProvider(id, draft(request)));
  }

  @DeleteMapping("/providers/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteProvider(@PathVariable String id) {
    models.deleteProvider(id);
  }

  @GetMapping("/providers/{id}/models")
  public List<String> providerModels(@PathVariable String id) {
    return models.providerModels(id);
  }

  @GetMapping("/slots")
  public SlotsResponse slots() {
    return new SlotsResponse(models.slots().stream().map(ModelSlotsResponses::slot).toList());
  }

  /**
   * Replaces the primary and/or fallback given in full: efforts and prices left out take the shipped
   * defaults ({@code none}, no enabled effort, no price) rather than the replaced assignment's values.
   */
  @PutMapping("/slots/{slot}")
  public SlotUpdateResponse updateSlot(@PathVariable String slot, @RequestBody SlotUpdateRequest request) {
    SlotChange change = models.updateSlot(Slot.fromWire(slot), assignment(request.primary()),
      assignment(request.fallback()), Boolean.TRUE.equals(request.clearFallback()),
      Boolean.TRUE.equals(request.acknowledgeReembed()));
    return new SlotUpdateResponse(ModelSlotsResponses.slot(change.slot()), change.restartRequired());
  }

  /**
   * Tests one model with one call on a saved provider ({@code providerId} alone), a new provider
   * ({@code draft} alone), or an unsaved edit of a saved provider (both).
   *
   * @throws IllegalArgumentException when neither {@code providerId} nor {@code draft} is set, or no
   *                                  slot or model is named
   */
  @PostMapping("/test")
  public ModelTestResponse test(@RequestBody ModelTestRequest request) {
    boolean saved = request.providerId() != null && !request.providerId().isBlank();
    boolean draft = request.draft() != null;
    if (!saved && !draft) {
      throw new IllegalArgumentException("name a saved providerId, a draft, or both");
    }
    if (request.model() == null || request.model().isBlank()) {
      throw new IllegalArgumentException("enter a model name");
    }
    Slot slot = Slot.fromWire(request.slot());
    if (saved && draft) {
      return ModelSlotsResponses.tier(models.testEdit(request.providerId(), draft(request.draft()), slot,
        request.model()));
    }
    return ModelSlotsResponses.tier(saved
      ? models.testSaved(request.providerId(), slot, request.model())
      : models.testDraft(draft(request.draft()), slot, request.model()));
  }

  @ExceptionHandler(SlotValidationException.class)
  public ResponseEntity<Map<String, Object>> invalid(SlotValidationException e) {
    return ResponseEntity.badRequest().body(body(e.code(), e.getMessage()));
  }

  @ExceptionHandler(ProviderInUseException.class)
  public ResponseEntity<Map<String, Object>> inUse(ProviderInUseException e) {
    Map<String, Object> body = body("provider_in_use", e.getMessage());
    body.put("slots", e.slots());
    return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
  }

  private static Map<String, Object> body(String code, String message) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", code);
    body.put("message", message);
    return body;
  }

  private static ProviderDraft draft(ProviderRequest r) {
    return new ProviderDraft(r.name(), r.dialect(), r.baseUrl(), r.apiKey(), r.apiVersion(), r.maxConcurrentCalls());
  }

  private static AssignmentDraft assignment(SlotAssignmentRequest r) {
    return r == null ? null : new AssignmentDraft(r.providerId(), r.model(), r.disabledEffort(), r.enabledEffort(),
      r.inputPricePerMillion(), r.outputPricePerMillion());
  }
}
