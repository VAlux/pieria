package dev.alvo.pieria.client;

import dev.alvo.pieria.api.request.ModelTestRequest;
import dev.alvo.pieria.api.request.ProviderRequest;
import dev.alvo.pieria.api.request.SlotUpdateRequest;
import dev.alvo.pieria.api.response.ModelTestResponse;
import dev.alvo.pieria.api.response.ProviderResponse;
import dev.alvo.pieria.api.response.SlotUpdateResponse;
import dev.alvo.pieria.api.response.SlotsResponse;

import java.time.Duration;
import java.util.List;

/**
 * Client for the daemon-wide model providers and slots ({@code /v1/models}). API keys only travel
 * to the daemon; no response carries one.
 */
public final class ModelsClient {
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final Duration TEST_TIMEOUT = Duration.ofSeconds(60);

  private final DaemonTransport transport;

  ModelsClient(DaemonTransport transport) {
    this.transport = transport;
  }

  public ModelsClient(String baseUrl) {
    this(new DaemonTransport(baseUrl));
  }

  public ModelsClient(String baseUrl, ClientIdentity identity) {
    this(new DaemonTransport(baseUrl, identity));
  }

  public List<ProviderResponse> providers() {
    return List.of(transport.parse(transport.get("/v1/models/providers", TIMEOUT), ProviderResponse[].class));
  }

  public ProviderResponse addProvider(ProviderRequest request) {
    return transport.parse(transport.post("/v1/models/providers", request, TIMEOUT), ProviderResponse.class);
  }

  public ProviderResponse updateProvider(String id, ProviderRequest request) {
    return transport.parse(transport.put(providerPath(id), request, TIMEOUT, false), ProviderResponse.class);
  }

  public void removeProvider(String id) {
    transport.delete(providerPath(id), TIMEOUT);
  }

  public SlotsResponse slots() {
    return transport.parse(transport.get("/v1/models/slots", TIMEOUT), SlotsResponse.class);
  }

  public SlotUpdateResponse setSlot(String slot, SlotUpdateRequest request) {
    return transport.parse(
      transport.put("/v1/models/slots/" + DaemonTransport.segment(slot), request, TIMEOUT, false),
      SlotUpdateResponse.class);
  }

  public ModelTestResponse test(ModelTestRequest request) {
    return transport.parse(transport.post("/v1/models/test", request, TEST_TIMEOUT), ModelTestResponse.class);
  }

  private static String providerPath(String id) {
    return "/v1/models/providers/" + DaemonTransport.segment(id);
  }
}
