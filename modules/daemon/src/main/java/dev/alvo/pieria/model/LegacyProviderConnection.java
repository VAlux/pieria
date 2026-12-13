package dev.alvo.pieria.model;

import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.model.slots.ProviderConnection;
import dev.alvo.pieria.model.slots.ProviderDialect;

/**
 * Temporary bridge from the file-configured provider to a {@link ProviderConnection}; removed with
 * {@code pieria.provider.*}.
 */
final class LegacyProviderConnection {

  private LegacyProviderConnection() {
  }

  static ProviderConnection of(PieriaProperties.Provider provider) {
    return new ProviderConnection("file", provider.name(),
      provider.isAzure() ? ProviderDialect.AZURE : ProviderDialect.OPENAI,
      provider.baseUrl(), provider.apiKey(), provider.apiVersion(), 1);
  }
}
