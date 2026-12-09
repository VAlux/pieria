package dev.alvo.pieria.documents.read.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.nio.charset.StandardCharsets;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import org.junit.jupiter.api.Test;

class SafeXmlTests {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void dtdIsRefused() {
    byte[] xml = utf8("<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><x>&e;</x>");
    assertThatThrownBy(() -> SafeXml.open(xml)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void dtdAfterAnXmlDeclarationIsRefused() {
    byte[] xml = utf8("<?xml version=\"1.0\"?>\n<!DOCTYPE x [<!ENTITY a 'b'>]><x>&a;</x>");
    assertThatThrownBy(() -> SafeXml.open(xml)).isInstanceOf(UnreadableDocumentException.class);
  }

  @Test
  void readsNamespacedElements() throws Exception {
    XMLStreamReader r = SafeXml.open(utf8("<a:x xmlns:a=\"urn:a\"><a:y>t</a:y></a:x>"));
    assertThat(r.getEventType()).isEqualTo(XMLStreamConstants.START_DOCUMENT);
    r.nextTag();
    assertThat(r.getNamespaceURI()).isEqualTo("urn:a");
    assertThat(r.getLocalName()).isEqualTo("x");
  }

  @Test
  void externalDtdOverHttpIsRefusedWithoutAnyRequest() throws Exception {
    var requests = new java.util.concurrent.atomic.AtomicInteger();
    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    try {
      byte[] xml =
          utf8("<!DOCTYPE x SYSTEM \"http://127.0.0.1:" + server.getAddress().getPort() + "/ext.dtd\"><x/>");
      assertThatThrownBy(() -> SafeXml.open(xml)).isInstanceOf(UnreadableDocumentException.class);
    } finally {
      server.stop(0);
    }
    assertThat(requests).hasValue(0);
  }

  @Test
  void externalDtdOnTheFileSystemIsRefused() throws Exception {
    java.nio.file.Path dtd = java.nio.file.Files.createTempFile("ext", ".dtd");
    try {
      java.nio.file.Files.writeString(dtd, "<!ENTITY e 'x'>");
      byte[] xml = utf8("<!DOCTYPE x SYSTEM \"" + dtd.toUri() + "\"><x>&e;</x>");
      assertThatThrownBy(() -> SafeXml.open(xml)).isInstanceOf(UnreadableDocumentException.class);
    } finally {
      java.nio.file.Files.deleteIfExists(dtd);
    }
  }

  /**
   * The JDK's own StAX parser is the one whose hardening SafeXml relies on; a provider named on the
   * classpath or in a system property (Woodstox, say) must not replace it.
   */
  @Test
  void theJdkParserIsUsedWhateverProviderIsConfigured() throws Exception {
    String property = "javax.xml.stream.XMLInputFactory";
    String previous = System.getProperty(property);
    System.setProperty(property, "com.example.NoSuchXmlInputFactory");
    try {
      XMLStreamReader reader = SafeXml.open("<a>text</a>".getBytes(StandardCharsets.UTF_8));
      assertThat(reader.next()).isEqualTo(XMLStreamConstants.START_ELEMENT);
    } finally {
      if (previous == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, previous);
      }
    }
  }
}

