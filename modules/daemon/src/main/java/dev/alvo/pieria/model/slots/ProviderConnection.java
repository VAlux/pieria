package dev.alvo.pieria.model.slots;

import dev.alvo.pieria.tools.ProviderUrls;

/**
 * A saved model provider: where to connect and how to authenticate. The key never appears in
 * {@link #toString()}.
 */
public record ProviderConnection(String id, String name, ProviderDialect dialect, String baseUrl, String apiKey,
                                 String apiVersion, int maxConcurrentCalls) {

  public boolean isLoopback() {
    return ProviderUrls.isLoopback(baseUrl);
  }

  @Override
  public String toString() {
    return "ProviderConnection[id=" + id + ", name=" + name + ", dialect=" + dialect + ", baseUrl=" + baseUrl
      + ", apiKey=***, apiVersion=" + apiVersion + ", maxConcurrentCalls=" + maxConcurrentCalls + "]";
  }
}
