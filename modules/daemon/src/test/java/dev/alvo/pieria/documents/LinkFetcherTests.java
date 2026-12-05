package dev.alvo.pieria.documents;

import com.sun.net.httpserver.HttpServer;
import dev.alvo.pieria.config.DocumentProperties;
import dev.alvo.pieria.documents.LinkFetcher.Fetched;
import dev.alvo.pieria.documents.LinkFetcher.LinkFetchException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.time.Duration;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LinkFetcherTests {

  private static final long MAX = 1024;

  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private LinkFetcher fetcher(boolean allowLoopback, Duration timeout) {
    return new LinkFetcher(new DocumentProperties(MAX, 50, timeout, 2000, false, allowLoopback));
  }

  private String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void redirect(String path, String to) {
    server.createContext(path, ex -> {
      ex.getResponseHeaders().add("Location", to);
      ex.sendResponseHeaders(302, -1);
      ex.close();
    });
  }

  private void body(String path, String type, byte[] bytes) {
    server.createContext(path, ex -> {
      if (type != null) {
        ex.getResponseHeaders().add("Content-Type", type);
      }
      ex.sendResponseHeaders(200, bytes.length);
      try (OutputStream out = ex.getResponseBody()) {
        out.write(bytes);
      }
    });
  }

  @Test
  void returnsContentTypeAndBytes() {
    body("/doc", "text/plain; charset=utf-8", "hello".getBytes());
    Fetched fetched = fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/doc");
    assertThat(fetched.contentType()).isEqualTo("text/plain; charset=utf-8");
    assertThat(fetched.body()).isEqualTo("hello".getBytes());
    assertThat(fetched.finalUrl()).isEqualTo(base() + "/doc");
    assertThat(fetched.fetchedAt()).isNotNull();
  }

  @Test
  void followsUpToFiveRedirects() {
    body("/end", "text/plain", "done".getBytes());
    redirect("/r5", "/end");
    for (int i = 4; i >= 1; i--) {
      redirect("/r" + i, "/r" + (i + 1));
    }
    Fetched fetched = fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/r1");
    assertThat(fetched.body()).isEqualTo("done".getBytes());
    assertThat(fetched.finalUrl()).isEqualTo(base() + "/end");

    redirect("/s6", "/end");
    for (int i = 5; i >= 0; i--) {
      redirect("/s" + i, "/s" + (i + 1));
    }
    assertThatThrownBy(() -> fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/s0"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("too many times");
  }

  @Test
  void checksEveryRedirectHop() throws IOException {
    InetAddress lan = lanAddress();
    assumeTrue(lan != null, "no non-loopback LAN address on this machine");
    HttpServer lanServer = HttpServer.create(new InetSocketAddress(lan, 0), 0);
    try {
      lanServer.createContext("/", ex -> {
        ex.getResponseHeaders().add("Location", base() + "/");
        ex.sendResponseHeaders(302, -1);
        ex.close();
      });
      lanServer.start();
      String url = "http://" + lan.getHostAddress() + ":" + lanServer.getAddress().getPort() + "/";
      assumeTrue(reachable(url), "the LAN address isn't reachable from this environment");
      assertThatThrownBy(() -> fetcher(false, Duration.ofSeconds(10)).fetch(url))
        .isInstanceOf(LinkFetchException.class)
        .hasMessageContaining("127.0.0.1");
    } finally {
      lanServer.stop(0);
    }
  }

  @Test
  void refusesLoopbackWhenNotAllowed() {
    assertThatThrownBy(() -> fetcher(false, Duration.ofSeconds(10)).fetch(base() + "/"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("127.0.0.1");
    assertThatThrownBy(() -> fetcher(false, Duration.ofSeconds(10)).check(base() + "/"))
      .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesRedirectToNonHttpScheme() {
    redirect("/x", "file:///etc/passwd");
    assertThatThrownBy(() -> fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/x"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("something other than a web page");
  }

  @Test
  void bodyCapEnforced() {
    body("/exact", "application/octet-stream", new byte[(int) MAX]);
    body("/big", "application/octet-stream", new byte[(int) MAX + 1]);
    assertThat(fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/exact").body()).hasSize((int) MAX);
    assertThatThrownBy(() -> fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/big"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("larger than");
  }

  @Test
  void bodyCapMessageNamesTwentyFiveMegabytes() {
    server.createContext("/huge", ex -> {
      ex.sendResponseHeaders(200, 0);
      try (OutputStream out = ex.getResponseBody()) {
        byte[] chunk = new byte[1 << 20];
        for (int i = 0; i < 26; i++) {
          out.write(chunk);
        }
      } catch (IOException ignored) {
        // client gave up at the cap
      }
    });
    LinkFetcher fetcher = new LinkFetcher(new DocumentProperties(26214400L, 50, Duration.ofSeconds(20), 2000, false, true));
    assertThatThrownBy(() -> fetcher.fetch(base() + "/huge"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessage("the link points to a file larger than 25 MB");
  }

  @Test
  void reportsHttpErrorStatus() {
    server.createContext("/gone", ex -> {
      ex.sendResponseHeaders(404, -1);
      ex.close();
    });
    assertThatThrownBy(() -> fetcher(true, Duration.ofSeconds(10)).fetch(base() + "/gone"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("HTTP 404");
  }

  @Test
  void reportsConnectionRefused() {
    int port = server.getAddress().getPort();
    server.stop(0);
    assertThatThrownBy(() -> fetcher(true, Duration.ofSeconds(10)).fetch("http://127.0.0.1:" + port + "/"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("could not");
  }

  @Test
  void stalledBodyTimesOut() {
    server.createContext("/slow", ex -> {
      ex.sendResponseHeaders(200, 1_000_000);
      try (OutputStream out = ex.getResponseBody()) {
        for (int i = 0; i < 100; i++) {
          out.write(1);
          out.flush();
          Thread.sleep(100);
        }
      } catch (IOException | InterruptedException ignored) {
        // client gave up
      }
    });
    long start = System.nanoTime();
    assertThatThrownBy(() -> fetcher(true, Duration.ofSeconds(2)).fetch(base() + "/slow"))
      .isInstanceOf(LinkFetchException.class)
      .hasMessageContaining("took longer than 2 seconds");
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
  }

  @Test
  void requestsExactlyTheCheckedLink() {
    LinkFetcher fetcher = fetcher(true, Duration.ofSeconds(5));
    assertThatThrownBy(() -> fetcher.check("http://127.0.0.1:80:80/")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fetcher.fetch("http://127.0.0.1:80:80/")).isInstanceOf(LinkFetchException.class);
    redirect("/bad", "http://example.com:80:80/");
    assertThatThrownBy(() -> fetcher.fetch(base() + "/bad")).isInstanceOf(LinkFetchException.class);
  }

  @Test
  void internationalizedHostsPassCheck() {
    fetcher(true, Duration.ofSeconds(5)).check("http://b\u00fccher.example/");
  }

  @Test
  void everyRedirectHopIsGuardedThroughAProxy() {
    String oldHost = System.getProperty("http.proxyHost");
    String oldPort = System.getProperty("http.proxyPort");
    String oldNon = System.getProperty("http.nonProxyHosts");
    int port = server.getAddress().getPort();
    redirect("/to-loop", "http://127.0.0.1:" + port + "/ok");
    redirect("/to-meta", "http://169.254.169.254/latest");
    redirect("/to-fine", "http://10.255.255.2/fine");
    body("/fine", "text/plain", "fine".getBytes());
    System.setProperty("http.proxyHost", "127.0.0.1");
    System.setProperty("http.proxyPort", String.valueOf(port));
    System.setProperty("http.nonProxyHosts", "");
    try {
      LinkFetcher fetcher = fetcher(false, Duration.ofSeconds(10));
      assertThat(fetcher.fetch("http://10.255.255.1/to-fine").body()).isEqualTo("fine".getBytes());
      assertThatThrownBy(() -> fetcher.fetch("http://10.255.255.1/to-loop"))
        .isInstanceOf(LinkFetchException.class).hasMessageContaining("127.0.0.1");
      assertThatThrownBy(() -> fetcher.fetch("http://10.255.255.1/to-meta"))
        .isInstanceOf(LinkFetchException.class).hasMessageContaining("169.254.169.254");
    } finally {
      restore("http.proxyHost", oldHost);
      restore("http.proxyPort", oldPort);
      restore("http.nonProxyHosts", oldNon);
    }
  }

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  @Test
  void rejectsNonHttpSchemes() {
    LinkFetcher fetcher = fetcher(true, Duration.ofSeconds(10));
    assertThatThrownBy(() -> fetcher.check("file:///etc/passwd")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> fetcher.check("ftp://x")).isInstanceOf(IllegalArgumentException.class);
    fetcher.check("https://example.com/a");
  }

  /** A plain request, to tell a refused redirect from a LAN address this environment can't reach. */
  private static boolean reachable(String url) {
    try {
      java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).GET().build(),
        java.net.http.HttpResponse.BodyHandlers.discarding());
      return true;
    } catch (IOException e) {
      return false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private static InetAddress lanAddress() throws IOException {
    for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
      if (!nic.isUp() || nic.isLoopback()) {
        continue;
      }
      for (InetAddress address : Collections.list(nic.getInetAddresses())) {
        if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
          return address;
        }
      }
    }
    return null;
  }
}
