package dev.alvo.pieria.documents;

import dev.alvo.pieria.tools.Hash;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * What makes two drops the same document. A file is its bytes; a link is its normalized URL. The
 * document id folds in the profile, as every content-addressed id does, so one file can live in
 * two profiles.
 */
public final class DocumentIdentity {

  private DocumentIdentity() {
  }

  public static String forBytes(byte[] bytes) {
    return "bytes:" + Hash.sha256Hex(bytes);
  }

  public static String forUrl(String url) {
    return "url:" + normalizeUrl(url);
  }

  /**
   * Lower-cases scheme and host, drops the default port and the fragment, and keeps path and query
   * exactly as given.
   *
   * @throws IllegalArgumentException when {@code url} is not an absolute http(s) URL
   */
  public static String normalizeUrl(String url) {
    if (url == null || url.isBlank()) {
      throw new IllegalArgumentException("url is required");
    }
    URI uri;
    try {
      uri = new URI(url.strip());
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("invalid url: " + url, e);
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) {
      throw new IllegalArgumentException("url must be http or https: " + url);
    }
    // URI#getHost is null for a non-ASCII (IDN) host, so the authority is split by hand.
    String authority = uri.getRawAuthority();
    if (authority == null || authority.isBlank()) {
      throw new IllegalArgumentException("url has no host: " + url);
    }
    int at = authority.lastIndexOf('@');
    if (at >= 0) {
      throw new IllegalArgumentException("links with a user name or password aren't supported");
    }
    String hostPort = authority.substring(at + 1);
    int colon = hostPort.lastIndexOf(':');
    String host = hostPort;
    String port = "";
    if (colon > hostPort.lastIndexOf(']')) {
      host = hostPort.substring(0, colon);
      port = hostPort.substring(colon + 1);
    }
    if (host.isEmpty()) {
      throw new IllegalArgumentException("url has no host: " + url);
    }
    if (!port.isEmpty() && (!port.matches("[0-9]{1,5}") || Integer.parseInt(port) > 65535)) {
      throw new IllegalArgumentException("invalid port in url: " + url);
    }
    if ((port.equals("80") && scheme.equals("http")) || (port.equals("443") && scheme.equals("https"))) {
      port = "";
    }
    StringBuilder out = new StringBuilder(scheme).append("://");
    out.append(host.toLowerCase(Locale.ROOT));
    if (!port.isEmpty()) {
      out.append(':').append(port);
    }
    if (uri.getRawPath() != null) {
      out.append(uri.getRawPath());
    }
    if (uri.getRawQuery() != null) {
      out.append('?').append(uri.getRawQuery());
    }
    return out.toString();
  }

  public static String documentId(String profileId, String identity) {
    return Hash.hash128(profileId, "doc", identity);
  }

  /** The source id of a document's memories; the {@code doc-} prefix is reserved for documents. */
  public static String sourceId(String documentId) {
    return "doc-" + documentId.substring(0, 16);
  }

  public static String sessionId(String documentId) {
    return "doc:" + documentId;
  }
}
