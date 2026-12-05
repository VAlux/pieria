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
}
