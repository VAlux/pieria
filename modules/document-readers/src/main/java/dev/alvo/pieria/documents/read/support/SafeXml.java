package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.io.ByteArrayInputStream;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * StAX with DTDs, external entities and entity expansion off; a DOCTYPE is refused outright. Always
 * the JDK's own parser, whose handling of these properties is what this relies on, never a provider
 * found on the classpath or named in a system property.
 */
public final class SafeXml {

  private SafeXml() {}

  /**
   * A namespace-aware reader positioned at the start of the document.
   *
   * @throws UnreadableDocumentException for a DOCTYPE or XML too broken to start reading
   */
  public static XMLStreamReader open(byte[] xml) {
    try {
      rejectDoctype(xml);
      return factory(false).createXMLStreamReader(new ByteArrayInputStream(xml));
    } catch (UnreadableDocumentException refused) {
      throw refused;
    } catch (XMLStreamException | RuntimeException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
  }

  /**
   * With DTD support off the parser skips a DOCTYPE silently, so walk the prolog with a reader that
   * reports it (external access still off) and refuse the document if one is there.
   */
  private static void rejectDoctype(byte[] xml) throws XMLStreamException {
    XMLStreamReader prolog = factory(true).createXMLStreamReader(new ByteArrayInputStream(xml));
    try {
      while (prolog.hasNext()) {
        int event = prolog.next();
        if (event == XMLStreamConstants.DTD) {
          throw new UnreadableDocumentException("the file could not be read");
        }
        if (event == XMLStreamConstants.START_ELEMENT) {
          return;
        }
      }
    } finally {
      prolog.close();
    }
  }

  private static XMLInputFactory factory(boolean reportDtd) {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, reportDtd);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
    factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory;
  }
}
