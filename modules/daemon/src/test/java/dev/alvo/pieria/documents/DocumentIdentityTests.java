package dev.alvo.pieria.documents;

import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.tools.Hash;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentIdentityTests {

  @Test
  void normalizeUrlLowercasesSchemeAndHostDropsDefaultPortAndFragment() {
    assertThat(DocumentIdentity.normalizeUrl("HTTPS://Example.COM:443/a?b=1#frag")).isEqualTo("https://example.com/a?b=1");
    assertThat(DocumentIdentity.normalizeUrl("http://x:80/")).isEqualTo("http://x/");
  }

  @Test
  void normalizeUrlKeepsNonDefaultPortsPathAndQueryAsGiven() {
    assertThat(DocumentIdentity.normalizeUrl("http://x:8080/A%20b/C?Q=1&r=%2F")).isEqualTo("http://x:8080/A%20b/C?Q=1&r=%2F");
    assertThat(DocumentIdentity.normalizeUrl("https://x:80/")).isEqualTo("https://x:80/");
  }

  @Test
  void normalizeUrlKeepsIpv6AndInternationalHostsWorking() {
    assertThat(DocumentIdentity.normalizeUrl("http://[::1]:80/p")).isEqualTo("http://[::1]/p");
    assertThat(DocumentIdentity.normalizeUrl("http://[::1]:8080/p")).isEqualTo("http://[::1]:8080/p");
    assertThat(DocumentIdentity.normalizeUrl("https://Bücher.example/x")).isEqualTo("https://bücher.example/x");
  }

  @Test
  void invalidUrlIsRejected() {
    assertThatThrownBy(() -> DocumentIdentity.normalizeUrl("not a url")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DocumentIdentity.normalizeUrl("/relative/path")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DocumentIdentity.normalizeUrl("mailto:a@b.c")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DocumentIdentity.normalizeUrl(null)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void linksWithCredentialsAreRefused() {
    for (String url : new String[] {"https://user@host/", "https://user:pass@host/f.pdf", "http://:pw@host/"}) {
      assertThatThrownBy(() -> DocumentIdentity.normalizeUrl(url))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("links with a user name or password aren't supported");
    }
  }

  @Test
  void badPortsAreRefused() {
    assertThatThrownBy(() -> DocumentIdentity.normalizeUrl("http://x:abc/")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> DocumentIdentity.normalizeUrl("http://x:99999/")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void identitiesAreContentOrUrlBased() {
    byte[] bytes = {1, 2, 3};

    assertThat(DocumentIdentity.forBytes(bytes)).isEqualTo("bytes:" + Hash.sha256Hex(bytes));
    assertThat(DocumentIdentity.forUrl("HTTP://A.com:80/x#y")).isEqualTo("url:http://a.com/x");
  }

  @Test
  void documentIdIsPerProfile() {
    String identity = DocumentIdentity.forBytes(new byte[] {1});

    String a = DocumentIdentity.documentId("p1", identity);

    assertThat(a).isEqualTo(Hash.hash128("p1", "doc", identity)).hasSize(32);
    assertThat(a).isEqualTo(DocumentIdentity.documentId("p1", identity));
    assertThat(a).isNotEqualTo(DocumentIdentity.documentId("p2", identity));
  }

  @Test
  void sourceAndSessionIdsDeriveFromTheDocumentId() {
    String id = DocumentIdentity.documentId("p1", "bytes:x");

    assertThat(DocumentIdentity.sourceId(id)).isEqualTo("doc-" + id.substring(0, 16)).matches(MemoryOrigin.SOURCE_ID_REGEX);
    assertThat(DocumentIdentity.sessionId(id)).isEqualTo("doc:" + id);
  }
}
