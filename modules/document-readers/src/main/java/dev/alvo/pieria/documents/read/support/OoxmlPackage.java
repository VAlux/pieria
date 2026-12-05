package dev.alvo.pieria.documents.read.support;

import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * What the Office Open XML readers share: the main part's content type, the relationships of a
 * part, and the title and modified time from {@code docProps/core.xml}.
 */
public final class OoxmlPackage {

  private static final String CONTENT_TYPES = "[Content_Types].xml";
  private static final String CORE = "docProps/core.xml";
  private static final List<String> MAIN_PARTS =
      List.of("/word/document.xml", "/xl/workbook.xml", "/ppt/presentation.xml");

  private final SafeZip zip;
  private final Map<String, String> overrides;

  private OoxmlPackage(SafeZip zip, Map<String, String> overrides) {
    this.zip = zip;
    this.overrides = overrides;
  }

  public static OoxmlPackage open(SafeZip zip) {
    return new OoxmlPackage(zip, overridesOf(zip.bytes(CONTENT_TYPES)));
  }

  /**
   * Does the probe look like an Office package whose content types declare {@code mainPartName}
   * (for example {@code /word/document.xml}) as a part? Must not throw.
   */
  public static boolean isOoxml(Probe probe, String mainPartName) {
    String types = probe.zipEntryText(CONTENT_TYPES);
    if (!probe.isZip() || types == null) {
      return false;
    }
    try {
      return overridesOf(types.getBytes(java.nio.charset.StandardCharsets.UTF_8))
          .containsKey(mainPartName);
    } catch (UnreadableDocumentException notXml) {
      return false;
    }
  }

  /** The content type declared for the Word, Excel or PowerPoint main part; null if none. */
  public String mainPartType() {
    for (String part : MAIN_PARTS) {
      String type = overrides.get(part);
      if (type != null) {
        return type;
      }
    }
    return null;
  }

  /**
   * The internal relationships of {@code partName} (no leading slash): relationship id to the part
   * path, resolved against the part's folder. External targets are left out.
   */
  public Map<String, String> relationships(String partName) {
    int slash = partName.lastIndexOf('/');
    String folder = slash < 0 ? "" : partName.substring(0, slash + 1);
    String rels = folder + "_rels/" + partName.substring(slash + 1) + ".rels";
    byte[] xml = zip.bytes(rels);
    Map<String, String> result = new LinkedHashMap<>();
    if (xml == null) {
      return result;
    }
    try {
      XMLStreamReader r = SafeXml.open(xml);
      while (r.hasNext()) {
        if (r.next() == XMLStreamConstants.START_ELEMENT
            && "Relationship".equals(r.getLocalName())
            && !"External".equals(r.getAttributeValue(null, "TargetMode"))) {
          String id = r.getAttributeValue(null, "Id");
          String target = r.getAttributeValue(null, "Target");
          if (id != null && target != null) {
            result.put(id, resolve(folder, target));
          }
        }
      }
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
    return result;
  }

  /** {@code dc:title} from the core properties; null if absent or blank. */
  public String title() {
    String title = coreValue("title");
    return title == null || title.isBlank() ? null : title.strip();
  }

  /** {@code dcterms:modified} from the core properties; null if absent or unparseable. */
  public Instant modified() {
    String value = coreValue("modified");
    if (value == null) {
      return null;
    }
    try {
      return Instant.parse(value.strip());
    } catch (DateTimeParseException notW3cdtf) {
      return null;
    }
  }

  private String coreValue(String localName) {
    byte[] xml = zip.bytes(CORE);
    if (xml == null) {
      return null;
    }
    try {
      XMLStreamReader r = SafeXml.open(xml);
      while (r.hasNext()) {
        if (r.next() == XMLStreamConstants.START_ELEMENT && localName.equals(r.getLocalName())) {
          return r.getElementText();
        }
      }
    } catch (XMLStreamException | UnreadableDocumentException broken) {
      return null;
    }
    return null;
  }

  private static Map<String, String> overridesOf(byte[] xml) {
    Map<String, String> result = new LinkedHashMap<>();
    if (xml == null) {
      return result;
    }
    try {
      XMLStreamReader r = SafeXml.open(xml);
      while (r.hasNext()) {
        if (r.next() == XMLStreamConstants.START_ELEMENT
            && "Override".equals(r.getLocalName())) {
          String part = r.getAttributeValue(null, "PartName");
          String type = r.getAttributeValue(null, "ContentType");
          if (part != null && type != null) {
            result.put(part, type);
          }
        }
      }
    } catch (XMLStreamException broken) {
      throw new UnreadableDocumentException("the file could not be read", broken);
    }
    return result;
  }

  private static String resolve(String folder, String target) {
    if (target.startsWith("/")) {
      return target.substring(1);
    }
    var segments = new java.util.ArrayDeque<String>();
    for (String s : (folder + target).split("/")) {
      if (s.equals("..")) {
        segments.pollLast();
      } else if (!s.isEmpty() && !s.equals(".")) {
        segments.addLast(s);
      }
    }
    return String.join("/", segments);
  }
}
