package dev.alvo.pieria.documents.read;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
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

  public static final String XLSX_MAIN =
      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml";
  public static final String XLSM_MAIN = "application/vnd.ms-excel.sheet.macroEnabled.main+xml";
  public static final String S_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
  public static final String R_NS =
      "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

  public static final String PPTX_MAIN =
      "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml";
  public static final String PPTM_MAIN =
      "application/vnd.ms-powerpoint.presentation.macroEnabled.main+xml";
  public static final String P_NS = "http://schemas.openxmlformats.org/presentationml/2006/main";
  public static final String A_NS = "http://schemas.openxmlformats.org/drawingml/2006/main";

  public static final String ODT_MIME = "application/vnd.oasis.opendocument.text";
  public static final String ODS_MIME = "application/vnd.oasis.opendocument.spreadsheet";
  public static final String ODP_MIME = "application/vnd.oasis.opendocument.presentation";

  /** The namespace declarations every OpenDocument test body can rely on. */
  public static final String ODF_NS =
      "xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\""
          + " xmlns:text=\"urn:oasis:names:tc:opendocument:xmlns:text:1.0\""
          + " xmlns:table=\"urn:oasis:names:tc:opendocument:xmlns:table:1.0\""
          + " xmlns:draw=\"urn:oasis:names:tc:opendocument:xmlns:drawing:1.0\""
          + " xmlns:style=\"urn:oasis:names:tc:opendocument:xmlns:style:1.0\""
          + " xmlns:presentation=\"urn:oasis:names:tc:opendocument:xmlns:presentation:1.0\""
          + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\"";

  private Fixtures() {}

  /**
   * An OpenDocument package: {@code mimetype} first, then {@code content.xml} and, when given,
   * {@code meta.xml}.
   */
  public static byte[] odf(String mimetype, String contentXml, String metaXml) {
    var entries = new LinkedHashMap<String, String>();
    entries.put("mimetype", mimetype);
    entries.put("content.xml", contentXml);
    if (metaXml != null) {
      entries.put("meta.xml", metaXml);
    }
    return zip(entries);
  }

  /** A {@code content.xml} whose body is {@code body} (inside {@code office:body}). */
  public static String odfContent(String automaticStyles, String body) {
    return "<office:document-content " + ODF_NS + "><office:automatic-styles>" + automaticStyles
        + "</office:automatic-styles><office:body>" + body + "</office:body></office:document-content>";
  }

  /** A {@code meta.xml} with a title and a {@code dc:date}; either may be null. */
  public static String odfMeta(String title, String date) {
    return "<office:document-meta " + ODF_NS + "><office:meta>"
        + (title == null ? "" : "<dc:title>" + title + "</dc:title>")
        + (date == null ? "" : "<dc:date>" + date + "</dc:date>")
        + "</office:meta></office:document-meta>";
  }

  /** One slide of {@link #pptx}: its part file name, full XML and optional notes slide XML. */
  public record Slide(String file, String xml, String notesXml) {}

  /** A presentation whose slides are {@code slideXmls}, in order, as slide1.xml, slide2.xml... */
  public static byte[] pptx(String... slideXmls) {
    var slides = new java.util.ArrayList<Slide>();
    for (int i = 0; i < slideXmls.length; i++) {
      slides.add(new Slide("slide" + (i + 1) + ".xml", slideXmls[i], null));
    }
    return pptx(slides, PPTX_MAIN);
  }

  /** A presentation whose {@code sldIdLst} lists {@code slides} in the given order. */
  public static byte[] pptx(List<Slide> slides, String mainType) {
    var presentation =
        new StringBuilder(
            "<p:presentation xmlns:p=\"" + P_NS + "\" xmlns:r=\"" + R_NS + "\"><p:sldIdLst>");
    var rels =
        new StringBuilder(
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
    var all = new LinkedHashMap<String, String>();
    all.put(
        "[Content_Types].xml",
        "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/ppt/presentation.xml\" ContentType=\"" + mainType + "\"/></Types>");
    int id = 1;
    for (Slide slide : slides) {
      presentation.append("<p:sldId id=\"").append(255 + id).append("\" r:id=\"rId").append(id).append("\"/>");
      rels.append("<Relationship Id=\"rId").append(id).append("\" Target=\"slides/").append(slide.file()).append("\"/>");
      all.put("ppt/slides/" + slide.file(), slide.xml());
      var slideRels =
          new StringBuilder(
              "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                  + "<Relationship Id=\"rId1\" Target=\"../slideLayouts/slideLayout1.xml\"/>");
      if (slide.notesXml() != null) {
        slideRels.append("<Relationship Id=\"rId2\" Target=\"../notesSlides/notes").append(slide.file()).append("\"/>");
        all.put("ppt/notesSlides/notes" + slide.file(), slide.notesXml());
      }
      all.put("ppt/slides/_rels/" + slide.file() + ".rels", slideRels.append("</Relationships>").toString());
      id++;
    }
    presentation.append("</p:sldIdLst></p:presentation>");
    all.put("ppt/presentation.xml", presentation.toString());
    all.put("ppt/_rels/presentation.xml.rels", rels.append("</Relationships>").toString());
    return zip(all);
  }

  /** One worksheet of {@link #xlsx}: its workbook name, state, part file name and full XML. */
  public record Sheet(String name, String state, String file, String xml) {}

  /** A worksheet whose {@code sheetData} holds {@code rowsXml}. */
  public static String sheetXml(String rowsXml) {
    return "<worksheet xmlns=\"" + S_NS + "\"><sheetData>" + rowsXml + "</sheetData></worksheet>";
  }

  /** A one-sheet workbook named {@code sheet}. */
  public static byte[] xlsx(String sheet, String rowsXml) {
    return xlsx(List.of(new Sheet(sheet, null, "sheet1.xml", sheetXml(rowsXml))), null, null, false, XLSX_MAIN);
  }

  /** A workbook with sheets in workbook order, optional shared strings and styles XML. */
  public static byte[] xlsx(
      List<Sheet> sheets, String sharedStringsXml, String stylesXml, boolean date1904, String mainType) {
    var workbook = new StringBuilder("<workbook xmlns=\"" + S_NS + "\" xmlns:r=\"" + R_NS + "\">");
    workbook.append("<workbookPr").append(date1904 ? " date1904=\"1\"" : "").append("/><sheets>");
    var rels = new StringBuilder("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">");
    var entries = new LinkedHashMap<String, String>();
    int id = 1;
    for (Sheet sheet : sheets) {
      workbook.append("<sheet name=\"").append(sheet.name()).append("\" sheetId=\"").append(id).append("\"");
      if (sheet.state() != null) {
        workbook.append(" state=\"").append(sheet.state()).append("\"");
      }
      workbook.append(" r:id=\"rId").append(id).append("\"/>");
      rels.append("<Relationship Id=\"rId").append(id).append("\" Target=\"worksheets/").append(sheet.file()).append("\"/>");
      entries.put("xl/worksheets/" + sheet.file(), sheet.xml());
      id++;
    }
    workbook.append("</sheets></workbook>");
    rels.append("</Relationships>");
    var all = new LinkedHashMap<String, String>();
    all.put(
        "[Content_Types].xml",
        "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
            + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"" + mainType + "\"/></Types>");
    all.put("xl/workbook.xml", workbook.toString());
    all.put("xl/_rels/workbook.xml.rels", rels.toString());
    if (sharedStringsXml != null) {
      all.put("xl/sharedStrings.xml", sharedStringsXml);
    }
    if (stylesXml != null) {
      all.put("xl/styles.xml", stylesXml);
    }
    all.putAll(entries);
    return zip(all);
  }

  /** A styles part: custom number formats, then one cell format per numFmtId in order. */
  public static String stylesXml(Map<Integer, String> customFormats, int... xfFormatIds) {
    var xml = new StringBuilder("<styleSheet xmlns=\"" + S_NS + "\">");
    if (!customFormats.isEmpty()) {
      xml.append("<numFmts count=\"").append(customFormats.size()).append("\">");
      customFormats.forEach((id, code) ->
          xml.append("<numFmt numFmtId=\"").append(id).append("\" formatCode=\"")
              .append(code.replace("\"", "&quot;")).append("\"/>"));
      xml.append("</numFmts>");
    }
    xml.append("<cellXfs count=\"").append(xfFormatIds.length).append("\">");
    for (int formatId : xfFormatIds) {
      xml.append("<xf numFmtId=\"").append(formatId).append("\"/>");
    }
    return xml.append("</cellXfs></styleSheet>").toString();
  }

  /** One spine item of {@link #epub}: its file name under {@code OEBPS/}, XHTML and linearity. */
  public record EpubChapter(String file, String xhtml, boolean linear) {
    public EpubChapter(String file, String xhtml) {
      this(file, xhtml, true);
    }
  }

  /** A chapter body: an XHTML page with the given body markup. */
  public static String xhtml(String body) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        + "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\">"
        + "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>t</title></head><body>"
        + body
        + "</body></html>";
  }

  /** An EPUB whose spine lists {@code chapters} in order; nav, ncx and encryption are optional. */
  public static byte[] epub(
      List<EpubChapter> chapters, String navXhtml, String ncxXml, String encryptionXml) {
    return epub(
        "<dc:title>Test Book</dc:title><dc:date>2020-01-02</dc:date>",
        chapters,
        navXhtml,
        ncxXml,
        encryptionXml,
        null);
  }

  /**
   * An EPUB with the given OPF {@code metadata} content, and optionally extra spine itemrefs
   * appended verbatim ({@code extraSpine}); files live under {@code OEBPS/}.
   */
  public static byte[] epub(
      String metadata,
      List<EpubChapter> chapters,
      String navXhtml,
      String ncxXml,
      String encryptionXml,
      String extraSpine) {
    var opf =
        new StringBuilder(
            "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" + metadata + "</metadata><manifest>");
    var spine = new StringBuilder("<spine" + (ncxXml != null ? " toc=\"ncx\"" : "") + ">");
    var files = new LinkedHashMap<String, String>();
    files.put("mimetype", "application/epub+zip");
    files.put(
        "META-INF/container.xml",
        "<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles>"
            + "<rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/>"
            + "</rootfiles></container>");
    if (encryptionXml != null) {
      files.put("META-INF/encryption.xml", encryptionXml);
    }
    int id = 1;
    for (EpubChapter c : chapters) {
      opf.append("<item id=\"c").append(id).append("\" href=\"").append(c.file())
          .append("\" media-type=\"application/xhtml+xml\"/>");
      spine.append("<itemref idref=\"c").append(id).append("\"")
          .append(c.linear() ? "" : " linear=\"no\"").append("/>");
      files.put("OEBPS/" + c.file(), c.xhtml());
      id++;
    }
    if (navXhtml != null) {
      opf.append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>");
      files.put("OEBPS/nav.xhtml", navXhtml);
    }
    if (ncxXml != null) {
      opf.append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>");
      files.put("OEBPS/toc.ncx", ncxXml);
    }
    if (extraSpine != null) {
      spine.append(extraSpine);
    }
    files.put("OEBPS/content.opf", opf.append("</manifest>").append(spine).append("</spine></package>").toString());
    return zip(files);
  }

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
