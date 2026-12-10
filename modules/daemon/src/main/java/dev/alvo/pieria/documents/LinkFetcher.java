package dev.alvo.pieria.documents;

import dev.alvo.pieria.config.DocumentProperties;
import dev.alvo.pieria.tools.net.AddressGuard;
import dev.alvo.pieria.tools.net.BlockedAddressException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.IDN;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Downloads a dropped link. Every hop (the link and each redirect target) must be http(s) and pass the
 * address guard, redirects are followed by hand, and the body is read under a hard size cap.
 *
 * <p>The guard resolves the host and the HTTP client resolves it again to connect, so a name that
 * changes its answer between the two is not caught (DNS rebinding); the guard keeps ordinary private
 * and loopback targets out, not a hostile DNS server. With a proxy configured (the default proxy
 * selector is used) the proxy resolves names, which is the same residual.
 */
@Component
public class LinkFetcher {

  private static final int MAX_REDIRECTS = 5;
  private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
  private static final String USER_AGENT = "Pieria/1.0";

  /** A downloaded link: where it ended up, its declared media type (may be null) and its bytes. */
  public record Fetched(String finalUrl, String contentType, byte[] body, Instant fetchedAt) {
  }

  /** A failed download, worded for the person who dropped the link. */
  public static class LinkFetchException extends RuntimeException {
    public LinkFetchException(String message) {
      super(message);
    }
  }

  private final HttpClient client = HttpClient.newBuilder()
    .version(HttpClient.Version.HTTP_1_1)
    .followRedirects(HttpClient.Redirect.NEVER)
    .connectTimeout(Duration.ofSeconds(10))
    .build();
  private final AddressGuard guard;
  private final long maxBytes;
  private final Duration timeout;

  public LinkFetcher(DocumentProperties properties) {
    this.guard = new AddressGuard(properties.allowLoopbackFetch() ? AddressGuard.Mode.ANY : AddressGuard.Mode.LOCAL_NETWORK);
    this.maxBytes = properties.maxFileBytes();
    this.timeout = properties.fetchTimeout();
  }

  /**
   * Checks a link at submit time without contacting it.
   *
   * @throws IllegalArgumentException when it is not an http(s) URL or its host is not allowed
   */
  public void check(String url) {
    try {
      validate(url);
    } catch (BlockedAddressException e) {
      throw new IllegalArgumentException("the link can't be fetched: " + e.getMessage(), e);
    }
  }

  public Fetched fetch(String url) {
    long deadline = System.nanoTime() + timeout.toNanos();
    URI current;
    try {
      current = validate(url);
    } catch (BlockedAddressException e) {
      throw refused(e);
    } catch (IllegalArgumentException e) {
      throw new LinkFetchException(e.getMessage());
    }
    for (int redirects = 0; ; redirects++) {
      HttpResponse<InputStream> response = send(current, deadline);
      int status = response.statusCode();
      if (REDIRECTS.contains(status)) {
        closeQuietly(response.body());
        if (redirects == MAX_REDIRECTS) {
          throw new LinkFetchException("the link redirected too many times (more than " + MAX_REDIRECTS + " redirects)");
        }
        String location = response.headers().firstValue("Location").orElse(null);
        if (location == null || location.isBlank()) {
          throw new LinkFetchException("the link redirected without saying where to");
        }
        current = redirectTarget(current, location);
        continue;
      }
      if (status / 100 != 2) {
        closeQuietly(response.body());
        throw new LinkFetchException("the link returned HTTP " + status);
      }
      byte[] body = readCapped(response.body(), deadline);
      return new Fetched(current.toString(), response.headers().firstValue("Content-Type").orElse(null), body, Instant.now());
    }
  }

  private URI redirectTarget(URI base, String location) {
    URI resolved;
    try {
      resolved = base.resolve(location.strip().replace(" ", "%20"));
    } catch (IllegalArgumentException e) {
      throw new LinkFetchException("the link redirected to an address that isn't valid");
    }
    String scheme = resolved.getScheme() == null ? "" : resolved.getScheme().toLowerCase();
    if (!scheme.equals("http") && !scheme.equals("https")) {
      throw new LinkFetchException("the link redirected to something other than a web page (" + scheme + ")");
    }
    try {
      return validate(resolved.toString());
    } catch (BlockedAddressException e) {
      throw refused(e);
    } catch (IllegalArgumentException e) {
      throw new LinkFetchException("the link redirected to an address that can't be fetched: " + e.getMessage());
    }
  }

  /**
   * Parses the link once, guards the host of that parse and returns that same URI, so what is
   * requested is exactly what was checked. A non-ASCII host is converted to its ASCII form first.
   */
  private URI validate(String url) {
    String normalized = DocumentIdentity.normalizeUrl(url);
    try {
      String authority = new URI(url.strip()).getRawAuthority();
      if (authority != null && !authority.startsWith("[") && authority.indexOf(':') != authority.lastIndexOf(':')) {
        throw new IllegalArgumentException("invalid port in url: " + url);
      }
    } catch (java.net.URISyntaxException e) {
      throw new IllegalArgumentException("invalid url: " + url, e);
    }
    int schemeEnd = normalized.indexOf("://") + 3;
    int authorityEnd = schemeEnd;
    while (authorityEnd < normalized.length() && "/?".indexOf(normalized.charAt(authorityEnd)) < 0) {
      authorityEnd++;
    }
    String hostPort = normalized.substring(schemeEnd, authorityEnd);
    int colon = hostPort.lastIndexOf(':');
    boolean bracketed = hostPort.startsWith("[");
    String host = colon > hostPort.lastIndexOf(']') ? hostPort.substring(0, colon) : hostPort;
    String port = host.length() == hostPort.length() ? "" : hostPort.substring(colon);
    URI uri = URI.create(normalized.substring(0, schemeEnd) + (bracketed ? host : IDN.toASCII(host)) + port
      + normalized.substring(authorityEnd));
    if (uri.getHost() == null) {
      throw new IllegalArgumentException("url has an unsupported host: " + url);
    }
    guard.accept(uri.getHost());
    return uri;
  }

  private HttpResponse<InputStream> send(URI uri, long deadline) {
    Duration remaining = remaining(deadline);
    HttpRequest request = HttpRequest.newBuilder(uri).GET()
      .timeout(remaining)
      .header("User-Agent", USER_AGENT)
      .header("Accept", "*/*")
      .build();
    try {
      return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    } catch (HttpConnectTimeoutException e) {
      throw new LinkFetchException("could not connect to " + uri.getHost() + " within 10 seconds");
    } catch (HttpTimeoutException e) {
      throw timedOut();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new LinkFetchException("the download was interrupted");
    } catch (ConnectException e) {
      throw new LinkFetchException("could not connect to " + uri.getHost());
    } catch (IOException e) {
      throw new LinkFetchException("could not download the link (" + e.getClass().getSimpleName() + ")");
    }
  }

  /** Reads at most {@code maxBytes} bytes; a stalled read is cut off when the overall deadline passes. */
  private byte[] readCapped(InputStream in, long deadline) {
    AtomicBoolean expired = new AtomicBoolean();
    CompletableFuture<Void> watchdog = null;
    try (in) {
      watchdog = CompletableFuture.runAsync(() -> {
        expired.set(true);
        closeQuietly(in);
      }, CompletableFuture.delayedExecutor(remaining(deadline).toNanos(), TimeUnit.NANOSECONDS));
      byte[] body = in.readNBytes((int) Math.min(maxBytes + 1, Integer.MAX_VALUE - 8));
      if (body.length > maxBytes) {
        throw new LinkFetchException("the link points to a file larger than " + megabytes() + " MB");
      }
      return body;
    } catch (IOException e) {
      if (expired.get()) {
        throw timedOut();
      }
      throw new LinkFetchException("the download was interrupted (" + e.getClass().getSimpleName() + ")");
    } finally {
      if (watchdog != null) {
        watchdog.cancel(false);
      }
    }
  }

  private Duration remaining(long deadline) {
    long nanos = deadline - System.nanoTime();
    if (nanos <= 0) {
      throw timedOut();
    }
    return Duration.ofNanos(nanos);
  }

  private LinkFetchException timedOut() {
    return new LinkFetchException("the link took longer than " + timeout.toSeconds() + " seconds to download");
  }

  private long megabytes() {
    return maxBytes / (1024 * 1024);
  }

  private static LinkFetchException refused(BlockedAddressException e) {
    return new LinkFetchException("the link can't be fetched: " + e.getMessage());
  }

  private static void closeQuietly(InputStream in) {
    try {
      in.close();
    } catch (IOException ignored) {
      // nothing to do
    }
  }
}
