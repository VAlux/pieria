package dev.alvo.pieria.tools;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderUrlsTests {

  @Test
  void appendsV1Once() {
    assertThat(ProviderUrls.openAiBase("http://127.0.0.1:11434/")).isEqualTo("http://127.0.0.1:11434/v1");
    assertThat(ProviderUrls.openAiBase("http://localhost:11434")).isEqualTo("http://localhost:11434/v1");
    assertThat(ProviderUrls.openAiBase("https://x/v1")).isEqualTo("https://x/v1");
  }

  @Test
  void v1IsNotDoubledAndTrailingSlashTrimmed() {
    assertThat(ProviderUrls.openAiBase("http://localhost:11434/v1/")).isEqualTo("http://localhost:11434/v1");
  }

  @Test
  void blankStaysBlank() {
    assertThat(ProviderUrls.openAiBase(null)).isEmpty();
    assertThat(ProviderUrls.openAiBase("  ")).isEmpty();
  }

  @Test
  void loopbackHosts() {
    assertThat(ProviderUrls.isLoopback("http://localhost:11434")).isTrue();
    assertThat(ProviderUrls.isLoopback("http://127.0.0.2")).isTrue();
    assertThat(ProviderUrls.isLoopback("http://[::1]:8080")).isTrue();
    assertThat(ProviderUrls.isLoopback("https://api.openai.com")).isFalse();
    assertThat(ProviderUrls.isLoopback("not a url")).isFalse();
    assertThat(ProviderUrls.isLoopback(null)).isFalse();
  }

  @Test
  void sameRootIgnoresSlashesV1AndCase() {
    assertThat(ProviderUrls.sameRoot("http://Host:11434/", "http://host:11434/v1")).isTrue();
    assertThat(ProviderUrls.sameRoot("https://a.example", "https://b.example")).isFalse();
    assertThat(ProviderUrls.sameRoot(null, " ")).isTrue();
  }
}
