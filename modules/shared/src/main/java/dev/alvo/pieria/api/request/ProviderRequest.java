package dev.alvo.pieria.api.request;

/**
 * Body of {@code POST /v1/models/providers} and {@code PUT /v1/models/providers/{id}}: a saved model
 * provider. The API key is write-only: no response returns it, and on an update a blank key keeps the
 * stored one only while the base URL stays the same. {@link #toString()} never prints the key.
 *
 * @param dialect            {@code openai} (any OpenAI-compatible endpoint) or {@code azure}
 * @param apiVersion         Azure API version; ignored for {@code openai}
 * @param maxConcurrentCalls how many structured calls may run on the provider at once; {@code null}
 *                           keeps the saved limit on an update and takes the default on a create
 */
public record ProviderRequest(String name, String dialect, String baseUrl, String apiKey, String apiVersion,
                              Integer maxConcurrentCalls) {

  @Override
  public String toString() {
    return "ProviderRequest[name=" + name + ", dialect=" + dialect + ", baseUrl=" + baseUrl + ", apiKey=***"
      + ", apiVersion=" + apiVersion + ", maxConcurrentCalls=" + maxConcurrentCalls + "]";
  }
}
