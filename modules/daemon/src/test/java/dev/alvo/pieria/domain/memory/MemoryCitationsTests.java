package dev.alvo.pieria.domain.memory;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.ingestion.model.Chunk;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryCitationsTests {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Six parts, one per page: part {@code i} is page {@code i + 1}. */
  private static final IngestCitations CITATIONS = new IngestCitations("doc-1", "pdf", "Q3 report.pdf", null,
    pages(6));

  /** Messages 2 to 5 of the ingest. */
  private static final Chunk CHUNK = new Chunk(1, 2, 5, List.of(), "");

  private static List<IngestCitations.PartRef> pages(int count) {
    List<IngestCitations.PartRef> parts = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      parts.add(new IngestCitations.PartRef(Map.of("page", i + 1), "page " + (i + 1)));
    }
    return parts;
  }

  private static JsonNode citation(String payload) {
    return MAPPER.readTree(payload).path("citation");
  }

  @Test
  void stampsThePartNamedBySourceMessageIndex() {
    String payload = MemoryCitations.withCitation("{\"source_message_index\":3,\"k\":\"v\"}", CITATIONS, CHUNK);

    JsonNode citation = citation(payload);
    assertThat(citation.path("document_id").asString()).isEqualTo("doc-1");
    assertThat(citation.path("format").asString()).isEqualTo("pdf");
    assertThat(citation.path("title").asString()).isEqualTo("Q3 report.pdf");
    assertThat(citation.path("part").asInt()).isEqualTo(3);
    assertThat(citation.path("label").asString()).isEqualTo("page 4");
    assertThat(citation.path("locator").path("page").asInt()).isEqualTo(4);
    assertThat(citation.has("url")).isTrue();
    assertThat(citation.path("url").isNull()).isTrue();
    assertThat(MAPPER.readTree(payload).path("k").asString()).isEqualTo("v");
  }

  @Test
  void anIndexWrittenAsTextNamesThePartToo() {
    String payload = MemoryCitations.withCitation("{\"source_message_index\":\"2\"}", CITATIONS, CHUNK);

    assertThat(citation(payload).path("part").asInt()).isEqualTo(2);
  }

  @Test
  void outOfChunkIndexGivesDocumentLevelCitation() {
    for (String index : List.of("9", "1", "-1", "6", "3.5", "\"three\"")) {
      String payload = MemoryCitations.withCitation("{\"source_message_index\":" + index + "}", CITATIONS, CHUNK);

      JsonNode citation = citation(payload);
      assertThat(citation.path("document_id").asString()).as(index).isEqualTo("doc-1");
      assertThat(citation.has("part")).as(index).isFalse();
      assertThat(citation.has("label")).as(index).isFalse();
      assertThat(citation.has("locator")).as(index).isFalse();
    }
  }

  @Test
  void anIndexInTheChunkButPastThePartsGivesDocumentLevelCitation() {
    IngestCitations twoParts = new IngestCitations("doc-1", "pdf", "Q3 report.pdf", null, pages(2));

    String payload = MemoryCitations.withCitation("{\"source_message_index\":3}", twoParts, CHUNK);

    assertThat(citation(payload).has("part")).isFalse();
  }

  @Test
  void missingIndexGivesDocumentLevelCitation() {
    String payload = MemoryCitations.withCitation("{}", CITATIONS, CHUNK);

    assertThat(citation(payload).path("title").asString()).isEqualTo("Q3 report.pdf");
    assertThat(citation(payload).has("part")).isFalse();
  }

  @Test
  void missingChunkGivesDocumentLevelCitation() {
    String payload = MemoryCitations.withCitation("{\"source_message_index\":3}", CITATIONS, null);

    assertThat(citation(payload).has("part")).isFalse();
  }

  @Test
  void aPayloadThatIsNotAnObjectStillGetsACitation() {
    for (String bad : Arrays.asList("not json", "[1,2]", "", "null", null)) {
      String payload = MemoryCitations.withCitation(bad, CITATIONS, CHUNK);

      assertThat(MemoryCitations.parse(payload)).as(String.valueOf(bad)).isPresent();
    }
  }

  @Test
  void modelCitationIsAlwaysRemoved() {
    String payload = MemoryCitations.withCitation("{\"k\":1,\"citation\":{\"document_id\":\"x\"},\"z\":2}", null, CHUNK);

    assertThat(payload).isEqualTo("{\"k\":1,\"z\":2}");
  }

  @Test
  void modelCitationIsReplacedWhenThereIsADocument() {
    String payload = MemoryCitations.withCitation(
      "{\"source_message_index\":3,\"citation\":{\"document_id\":\"x\",\"part\":0}}", CITATIONS, CHUNK);

    assertThat(citation(payload).path("document_id").asString()).isEqualTo("doc-1");
    assertThat(citation(payload).path("part").asInt()).isEqualTo(3);
  }

  @Test
  void withoutCitationsOrAModelCitationThePayloadIsReturnedAsIs() {
    for (String payload : Arrays.asList("{ \"k\" : 1 }", "not json", "[1]", "", null)) {
      assertThat(MemoryCitations.withCitation(payload, null, CHUNK)).as(String.valueOf(payload)).isSameAs(payload);
    }
  }

  @Test
  void parseRoundTrips() {
    IngestCitations linked = new IngestCitations("doc-2", "html", "Guide", "https://example.com/guide",
      List.of(new IngestCitations.PartRef(Map.of("section", "Install"), "section Install")));
    Chunk chunk = new Chunk(0, 0, 0, List.of(), "");

    Citation parsed = MemoryCitations.parse(
      MemoryCitations.withCitation("{\"source_message_index\":0}", linked, chunk)).orElseThrow();

    assertThat(parsed).isEqualTo(new Citation("doc-2", "html", "Guide", 0, "section Install",
      Map.of("section", "Install"), "https://example.com/guide"));
  }

  @Test
  void parseOfADocumentLevelCitationHasNoPart() {
    Citation parsed = MemoryCitations.parse(MemoryCitations.withCitation("{}", CITATIONS, CHUNK)).orElseThrow();

    assertThat(parsed).isEqualTo(new Citation("doc-1", "pdf", "Q3 report.pdf", null, null, null, null));
  }

  @Test
  void parseIgnoresMissingOrMalformedCitations() {
    for (String payload : Arrays.asList(null, "", "not json", "[1]", "{}", "{\"citation\":\"x\"}",
      "{\"citation\":{}}", "{\"citation\":{\"document_id\":7}}")) {
      assertThat(MemoryCitations.parse(payload)).as(String.valueOf(payload)).isEmpty();
    }
  }

  @Test
  void parseSkipsFieldsOfTheWrongType() {
    Citation parsed = MemoryCitations.parse(
      "{\"citation\":{\"document_id\":\"d\",\"format\":1,\"part\":\"x\",\"locator\":[1],\"label\":true}}")
      .orElseThrow();

    assertThat(parsed).isEqualTo(new Citation("d", null, null, null, null, null, null));
  }
}
