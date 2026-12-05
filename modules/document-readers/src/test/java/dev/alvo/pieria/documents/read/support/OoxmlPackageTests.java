package dev.alvo.pieria.documents.read.support;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.documents.read.Fixtures;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadLimits;
import java.time.Instant;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;

class OoxmlPackageTests {

  @Test
  void relationshipsResolveAgainstThePartDirectory() {
    var entries = new LinkedHashMap<String, String>();
    entries.put(
        "[Content_Types].xml",
        "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/x-main\"/></Types>");
    entries.put(
        "xl/_rels/workbook.xml.rels",
        "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\" Type=\"t\" Target=\"worksheets/sheet1.xml\"/>"
            + "<Relationship Id=\"rId2\" Type=\"t\" Target=\"/xl/sharedStrings.xml\"/>"
            + "<Relationship Id=\"rId3\" Type=\"t\" Target=\"../docProps/x.xml\"/>"
            + "<Relationship Id=\"rId4\" Type=\"t\" Target=\"http://example.com\" TargetMode=\"External\"/>"
            + "</Relationships>");
    OoxmlPackage pkg = OoxmlPackage.open(SafeZip.open(Fixtures.zip(entries), ReadLimits.standard()));
    assertThat(pkg.mainPartType()).isEqualTo("application/x-main");
    assertThat(pkg.relationships("xl/workbook.xml"))
        .containsOnly(
            java.util.Map.entry("rId1", "xl/worksheets/sheet1.xml"),
            java.util.Map.entry("rId2", "xl/sharedStrings.xml"),
            java.util.Map.entry("rId3", "docProps/x.xml"));
    assertThat(pkg.relationships("nothing.xml")).isEmpty();
    assertThat(pkg.title()).isNull();
    assertThat(pkg.modified()).isNull();
  }

  @Test
  void corePropertiesGiveTitleAndModified() {
    byte[] bytes = Fixtures.docxWithCore("<w:document xmlns:w=\"" + Fixtures.W_NS + "\"/>", "Q3 plan", "2026-11-02T10:11:12Z");
    OoxmlPackage pkg = OoxmlPackage.open(SafeZip.open(bytes, ReadLimits.standard()));
    assertThat(pkg.title()).isEqualTo("Q3 plan");
    assertThat(pkg.modified()).isEqualTo(Instant.parse("2026-11-02T10:11:12Z"));
  }

  @Test
  void isOoxmlLooksAtTheMainPartOverride() {
    byte[] docx = Fixtures.docx("<w:document xmlns:w=\"" + Fixtures.W_NS + "\"/>");
    Probe probe = Probe.of(docx, null, ReadLimits.standard());
    assertThat(OoxmlPackage.isOoxml(probe, "/word/document.xml")).isTrue();
    assertThat(OoxmlPackage.isOoxml(probe, "/xl/workbook.xml")).isFalse();
    assertThat(OoxmlPackage.isOoxml(Probe.of(new byte[] {'a'}, null, ReadLimits.standard()), "/word/document.xml"))
        .isFalse();
  }
}
