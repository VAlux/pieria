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

  private Fixtures() {}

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
