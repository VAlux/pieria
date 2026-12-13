package dev.alvo.pieria.tools;

import java.net.InetAddress;
import java.net.URI;

/**
 * Base-URL rules shared by everything that talks to a model provider.
 */
public final class ProviderUrls {

  private ProviderUrls() {
  }

  /**
   * The OpenAI Java SDK posts to {@code {base}/chat/completions} without inserting {@code /v1}, so it
   * must already be on the base URL: strips trailing slashes and appends {@code /v1} unless present.
   */
  public static String openAiBase(String baseUrl) {
    String base = baseUrl == null ? "" : baseUrl.strip().replaceAll("/+$", "");
    return base.isEmpty() || base.endsWith("/v1") ? base : base + "/v1";
  }

  /**
   * True when the URL's host is {@code localhost}, in {@code 127.0.0.0/8}, or {@code ::1}.
   */
  public static boolean isLoopback(String baseUrl) {
    if (baseUrl == null || baseUrl.isBlank()) {
      return false;
    }
    try {
      String host = URI.create(baseUrl.strip()).getHost();
      if (host == null) {
        return false;
      }
      if (host.startsWith("[") && host.endsWith("]")) {
        host = host.substring(1, host.length() - 1);
      }
      if (host.equalsIgnoreCase("localhost")) {
        return true;
      }
      boolean literal = host.contains(":") || host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
      return literal && InetAddress.getByName(host).isLoopbackAddress();
    } catch (Exception e) {
      return false;
    }
  }
}
