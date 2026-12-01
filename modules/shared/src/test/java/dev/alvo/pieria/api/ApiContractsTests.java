package dev.alvo.pieria.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.alvo.pieria.api.request.CodeIndexRequest;
import dev.alvo.pieria.api.request.IngestRequest;
import dev.alvo.pieria.api.request.RecallRequest;
import dev.alvo.pieria.api.request.RememberRequest;
import dev.alvo.pieria.api.response.CodeIndexResponse;
import dev.alvo.pieria.api.response.ErrorResponse;
import dev.alvo.pieria.api.response.ExportLineResponse;
import dev.alvo.pieria.api.response.MemoryResponse;
import dev.alvo.pieria.api.response.SleepRunListResponse;
import dev.alvo.pieria.api.response.SleepRunResponse;
import dev.alvo.pieria.api.response.SleepStartResponse;
import dev.alvo.pieria.api.response.SleepStatusResponse;
import dev.alvo.pieria.api.response.RecallResponse;
import java.time.Instant;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

/**
 * Verifies on the JVM that {@link ApiContracts} discovers every request/response DTO — including
 * nested records — that {@link ApiContractFeature} would register for native reflection. This is the
 * safety net for the Feature: the {@code RuntimeReflection} calls only fire during nativeCompile, but
 * the discovery they depend on is exercised here.
 */
class ApiContractsTests {

  @Test
  void discoversEveryRequestAndResponseDtoIncludingNestedRecords() {
    Set<Class<?>> types = ApiContracts.all(getClass().getClassLoader());

    assertThat(types).contains(
      // top-level requests
      CodeIndexRequest.class,
      IngestRequest.class,
      RecallRequest.class,
      RememberRequest.class,
      // nested request records (the case that triggered the original native-image failure)
      CodeIndexRequest.FileDto.class,
      IngestRequest.MessageDto.class,
      // responses, incl. deeply nested records
      CodeIndexResponse.class,
      ErrorResponse.class,
      ExportLineResponse.class,
      ExportLineResponse.ExportMemory.class,
      RecallResponse.class,
      RecallResponse.CodeEvidence.class,
      RecallResponse.RecallDebug.class,
      RecallResponse.RecallDebug.Provenance.class,
      RecallResponse.RecallDebug.ChannelDiagnostic.class,
      RecallResponse.RecallDebug.RerankDiagnostic.class,
      // sleep
      SleepStartResponse.class,
      SleepStatusResponse.class,
      SleepRunResponse.class,
      SleepRunListResponse.class);
  }

  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final Instant SLEPT = Instant.parse("2026-11-30T03:12:00Z");

  private static MemoryResponse memory() {
    return new MemoryResponse("m1", "fact", "c", null, "s", false, null, SLEPT);
  }

  @Test
  void memoryResponseOmitsSleepFieldsUntilStamped() {
    JsonNode plain = MAPPER.valueToTree(memory());
    assertThat(plain.has("sleptAt")).isFalse();
    assertThat(plain.has("sleepRunId")).isFalse();

    JsonNode stamped = MAPPER.valueToTree(memory().withSleep(SLEPT, "run-1"));
    assertThat(stamped.get("sleptAt").asString()).isEqualTo("2026-11-30T03:12:00Z");
    assertThat(stamped.get("sleepRunId").asString()).isEqualTo("run-1");
  }

  @Test
  void everyMemoryResponseCopyKeepsTheSleepStamp() {
    MemoryResponse stamped = memory().withSleep(SLEPT, "run-1");
    for (MemoryResponse copy : new MemoryResponse[] {stamped.withOrigin(null), stamped.withValidity(java.util.List.of()),
        stamped.withAssertions(java.util.List.of()), stamped.withProfile("p")}) {
      assertThat(copy.sleptAt()).isEqualTo(SLEPT);
      assertThat(copy.sleepRunId()).isEqualTo("run-1");
    }
  }

  @Test
  void exportMemorySerializesSleepFieldsOnlyWhenStamped() {
    ExportLineResponse line = new ExportLineResponse("p",
      new ExportLineResponse.ExportMemory("m1", "fact", "c", null, "s", false, null, "2026-01-01T00:00:00Z"));

    JsonNode plain = MAPPER.valueToTree(line).get("memory");
    assertThat(plain.has("sleptAt")).isFalse();
    assertThat(plain.has("sleepRunId")).isFalse();

    JsonNode stamped = MAPPER.valueToTree(line.withSleep("2026-11-30T03:12:00Z", "run-1")).get("memory");
    assertThat(stamped.get("sleptAt").asString()).isEqualTo("2026-11-30T03:12:00Z");
    assertThat(stamped.get("sleepRunId").asString()).isEqualTo("run-1");
  }

  @Test
  void discoversOnlyTypesInTheTwoContractPackages() {
    Set<Class<?>> types = ApiContracts.all(getClass().getClassLoader());

    assertThat(types).isNotEmpty();
    assertThat(types).allSatisfy(type -> assertThat(type.getName())
      .matches("dev\\.alvo\\.pieria\\.api\\.(request|response)\\..+"));
  }
}
