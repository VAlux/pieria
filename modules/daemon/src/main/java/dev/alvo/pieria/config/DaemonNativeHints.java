package dev.alvo.pieria.config;

import dev.alvo.pieria.api.response.AssessmentStatusResponse;
import dev.alvo.pieria.api.response.ReassessResponse;
import dev.alvo.pieria.api.response.ReassessResult;
import dev.alvo.pieria.api.response.SleepResult;
import dev.alvo.pieria.api.response.SleepRunListResponse;
import dev.alvo.pieria.api.response.SleepRunResponse;
import dev.alvo.pieria.api.response.SleepStartResponse;
import dev.alvo.pieria.api.response.SleepStatusResponse;
import dev.alvo.pieria.graph.GraphAdoptionResult;
import dev.alvo.pieria.harvest.BundledHarvesters;
import dev.alvo.pieria.code.PieriaTreeSitterLibraryLookup;
import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.config.model.DiscoveryConfig;
import dev.alvo.pieria.config.model.PieriaConfigFile;
import dev.alvo.pieria.config.schema.ConfigField;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.TypeReference;

/**
 * Native-image reflection hints for daemon-specific reflective types: the TOML-bound config model,
 * Spring AI structured-output DTOs, and the Azure provider types.
 *
 * <p>The shared {@code api.request}/{@code api.response} DTOs are <em>not</em> registered here — they
 * are auto-discovered for every native binary by {@code dev.alvo.pieria.api.ApiContractFeature}
 * (wired via {@code --features=} in each module's build), so they need no hand-maintained list.
 */
public class DaemonNativeHints implements RuntimeHintsRegistrar {

  private static String[] azureProviderTypes() {
    return new String[]{
      "com.openai.azure.AzureOpenAIServiceVersion",
      "com.openai.azure.AzureOpenAIServiceVersion$Companion",
      "com.openai.azure.credential.AzureApiKeyCredential",
      "com.openai.credential.Credential",
      "dev.alvo.pieria.config.ProviderEnvironmentPostProcessor"
    };
  }

  private static String[] openAiErrorModelTypes() {
    return new String[]{
      "com.openai.models.ErrorObject"
    };
  }

  private static String[] modelGatewayDtoTypes() {
    String owner = "dev.alvo.pieria.model.OpenAiModelGateway$";
    return new String[]{
      owner + "UnifiedCandidateDto",
      "dev.alvo.pieria.domain.temporal.ConflictDecision",
      owner + "UnifiedCandidateList",
      owner + "VerificationDto",
      owner + "VerificationItemDto",
      owner + "BatchVerificationDto",
      owner + "ClassificationDto",
      owner + "ClassificationItemDto",
      owner + "BatchClassificationDto",
      owner + "QueryAnalysisDto",
      owner + "GraphDto",
      owner + "GraphItemDto",
      owner + "BatchGraphDto",
      owner + "EntityDto",
      owner + "TripleDto"
    };
  }

  private static Class<?>[] configModelTypes() {
    return new Class<?>[]{
      DaemonOverrides.class,
      DaemonOverrides.Ingestion.class,
      DaemonOverrides.Retrieval.class,
      DaemonOverrides.Wiki.class,
      DaemonOverrides.Sleep.class,
      DaemonOverrides.Importance.class,
      dev.alvo.pieria.wiki.WikiData.Bundle.class,
      dev.alvo.pieria.wiki.WikiData.Evidence.class,
      dev.alvo.pieria.wiki.WikiData.Link.class,
      dev.alvo.pieria.domain.temporal.TemporalSnapshot.class,
      PieriaConfigFile.class,
      DiscoveryConfig.class,
      // Every config controller method below declares a plain JsonNode return type and serializes
      // through ConfigCodec.toNode(...) — invisible to Spring's ControllerMappingReflectiveProcessor,
      // which reads declared method signatures, not what a method actually returns at runtime. These
      // four are reached only by this hand-maintained list.
      ConfigField.class,
      GlobalConfigEntry.class,
      GlobalConfigService.ApplyResult.class,
      ProfileConfigDetail.class
    };
  }

  /**
   * The sleep task's result is built with {@code ObjectMapper.valueToTree(...)} and stored as JSON,
   * so Spring's controller processing never sees those records; the sleep responses are returned
   * from controller methods but are listed with them so one list covers everything sleep serializes.
   */
  private static Class<?>[] sleepTypes() {
    return new Class<?>[]{
      SleepResult.class,
      SleepResult.Graph.class,
      SleepResult.Contradictions.class,
      SleepResult.Clusters.class,
      GraphAdoptionResult.class,
      SleepStartResponse.class,
      SleepStatusResponse.class,
      SleepRunResponse.class,
      SleepRunListResponse.class,
      ReassessResult.class,
      ReassessResponse.class,
      AssessmentStatusResponse.class
    };
  }

  @Override
  public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
    BundledHarvesters.IDS.forEach(id -> hints.resources().registerPattern(BundledHarvesters.resourcePath(id)));
    for (Class<?> type : configModelTypes()) {
      hints.reflection().registerType(type,
        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
        MemberCategory.INVOKE_PUBLIC_METHODS);
    }
    for (Class<?> type : sleepTypes()) {
      hints.reflection().registerType(type,
        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
        MemberCategory.INVOKE_PUBLIC_METHODS);
    }
    // Structured-output DTOs are private records nested in OpenAiModelGateway, parsed from model
    // JSON by Spring AI's BeanOutputConverter (Jackson). They are registered by binary name because
    // they are not visible here; declared constructors reach the private canonical constructor and
    // public methods reach the record accessors that Jackson reflects over.
    for (String type : modelGatewayDtoTypes()) {
      hints.reflection().registerType(TypeReference.of(type),
        MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
        MemberCategory.INVOKE_PUBLIC_METHODS);
    }
    // Azure OpenAI / Microsoft Foundry types reached reflectively when pieria.provider.type=azure:
    // the EnvironmentPostProcessor + ConfigurationPropertiesBinding converter bind the api service
    // version, and the OpenAI SDK builds the Azure client from an API-key credential. Registered by
    // binary name so the OpenAI SDK need not be on the AOT compile path of this registrar. The SDK
    // ships some of its own hints; extend this list as nativeCompile surfaces gaps.
    for (String type : azureProviderTypes()) {
      hints.reflection().registerType(TypeReference.of(type),
        MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS,
        MemberCategory.INVOKE_PUBLIC_METHODS);
    }
    // OpenAI SDK error-body model, deserialized by com.openai.core.handlers.ErrorHandler on any
    // non-2xx provider response (400/422/429/5xx). Its @JsonCreator constructor is non-public and its
    // @JsonAnySetter (putAdditionalProperty) is a *private* method, so INVOKE_PUBLIC_* cannot reach
    // them — Jackson's reflective invoke then throws MissingReflectionRegistrationError. Because that
    // is an Error (not an Exception), the SDK's `catch (Exception)` in errorBodyHandler does NOT catch
    // it: it escapes and masks the real HTTP error as an opaque "extraction failed". Register declared
    // members so the true provider error surfaces (as the SDK's typed RateLimit/BadRequest/… exception)
    // instead of crashing the call.
    for (String type : openAiErrorModelTypes()) {
      hints.reflection().registerType(TypeReference.of(type),
        MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
        MemberCategory.INVOKE_DECLARED_METHODS);
    }
    // The Tree-sitter NativeLibraryLookup SPI is instantiated reflectively by jtreesitter's
    // ServiceLoader at runtime (to point it at the bundled libtree-sitter core); register its
    // constructor so the lookup survives in the native image.
    hints.reflection().registerType(PieriaTreeSitterLibraryLookup.class,
      MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS);
  }
}
