package dev.alvo.pieria.documents.read;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds small in-memory documents for reader tests. */
public final class Fixtures {

  public static final String WORD_MAIN =
      "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";
  public static final String WORD_MACRO_MAIN =
      "application/vnd.ms-word.document.macroEnabled.main+xml";
  public static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

  private Fixtures() {}

  /** A zip with the entries in the given order. */
  public static byte[] zip(LinkedHashMap<String, String> entries) {
    var out = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(out)) {
      for (Map.Entry<String, String> e : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(e.getKey()));
        zip.write(e.getValue().getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  public static byte[] docx(String documentXml) {
    return docx(documentXml, null);
  }

  public static byte[] docx(String documentXml, String stylesXml) {
    return word(documentXml, stylesXml, null, WORD_MAIN);
  }

  /** A macro-enabled Word document: only the main part's content type differs. */
  public static byte[] docm(String documentXml) {
    return word(documentXml, null, null, WORD_MACRO_MAIN);
  }

  /** A Word document with {@code docProps/core.xml} carrying a title and a modified instant. */
  public static byte[] docxWithCore(String documentXml, String title, String modifiedIso) {
    String core =
        "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\""
            + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
            + " xmlns:dcterms=\"http://purl.org/dc/terms/\">"
            + "<dc:title>"
            + title
            + "</dc:title><dcterms:modified>"
            + modifiedIso
            + "</dcterms:modified></cp:coreProperties>";
    return word(documentXml, null, core, WORD_MAIN);
  }

  private static byte[] word(String documentXml, String stylesXml, String coreXml, String mainType) {
    var entries = new LinkedHashMap<String, String>();
    entries.put(
        "[Content_Types].xml",
        "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/word/document.xml\" ContentType=\""
            + mainType
            + "\"/></Types>");
    entries.put("word/document.xml", documentXml);
    if (stylesXml != null) {
      entries.put("word/styles.xml", stylesXml);
    }
    if (coreXml != null) {
      entries.put("docProps/core.xml", coreXml);
    }
    return zip(entries);
  }
}
