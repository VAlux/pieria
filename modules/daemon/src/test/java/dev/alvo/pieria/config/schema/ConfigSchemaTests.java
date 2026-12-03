package dev.alvo.pieria.config.schema;

import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.TraceProperties;
import dev.alvo.pieria.config.model.DaemonOverrides;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The schema carries human copy; the KEYS must stay in lockstep with DaemonOverrides, or the
 * console would offer a field the daemon rejects (or silently hide one it accepts).
 */
class ConfigSchemaTests {

  private static final String TRACE_PREFIX = "pieria.ingestion.trace.";
  private static final String SLEEP_PREFIX = "pieria.sleep.";
  private static final String IMPORTANCE_PREFIX = "pieria.importance.";
  private static final String RETRIEVAL_PREFIX = "pieria.retrieval.";

  private final ConfigSchemaService schema = new ConfigSchemaService();

  @Test
  void noReminisceSurfaceRemains() {
    assertThat(schema.all()).noneMatch(f -> f.key().contains("reminisc"));
  }

  @Test
  void profileScopedKeysMatchDaemonOverridesExactly() {
    Set<String> fromCode = new LinkedHashSet<>();
    for (RecordComponent section : DaemonOverrides.class.getRecordComponents()) {
      kebabComponentNames(section.getType().asSubclass(Record.class))
        .forEach(name -> fromCode.add(section.getName() + "." + name));
    }

    Set<String> fromSchema = schema.forScope("profile").stream()
      .map(ConfigField::key)
      .collect(Collectors.toCollection(LinkedHashSet::new));

    assertThat(fromSchema).containsExactlyInAnyOrderElementsOf(fromCode);
  }

  // The global scope has no DaemonOverrides to check against, so a mistyped global key would write
  // to pieria.properties and bind to nothing — silently. TraceProperties is a record with the same
  // kebab-case binding rule, so its components can be checked the same way the profile keys are.
  @Test
  void traceKeysMatchTracePropertiesExactly() {
    Set<String> fromCode = kebabComponentNames(TraceProperties.class).stream()
      .map(name -> TRACE_PREFIX + name)
      .collect(Collectors.toCollection(LinkedHashSet::new));

    Set<String> fromSchema = schema.forScope("global").stream()
      .map(ConfigField::key)
      .filter(key -> key.startsWith(TRACE_PREFIX))
      .collect(Collectors.toCollection(LinkedHashSet::new));

    assertThat(fromSchema).containsExactlyInAnyOrderElementsOf(fromCode);
  }

  // Same drift guard for the sleep tree: a SleepProperties component without a schema entry would be
  // unreachable from the console, and a schema key without a component would bind to nothing.
  @Test
  void sleepKeysMatchSleepPropertiesExactly() {
    Set<String> fromCode = kebabComponentNames(SleepProperties.class).stream()
      .map(name -> SLEEP_PREFIX + name)
      .collect(Collectors.toCollection(LinkedHashSet::new));

    Set<String> fromSchema = schema.forScope("global").stream()
      .map(ConfigField::key)
      .filter(key -> key.startsWith(SLEEP_PREFIX))
      .collect(Collectors.toCollection(LinkedHashSet::new));

    assertThat(fromSchema).containsExactlyInAnyOrderElementsOf(fromCode);
  }

  @Test
  void importanceKeysMatchImportancePropertiesExactly() {
    Set<String> fromCode = kebabComponentNames(ImportanceProperties.class).stream()
      .map(name -> IMPORTANCE_PREFIX + name)
      .collect(Collectors.toCollection(LinkedHashSet::new));

    Set<String> fromSchema = schema.forScope("global").stream()
      .map(ConfigField::key)
      .filter(key -> key.startsWith(IMPORTANCE_PREFIX))
      .collect(Collectors.toCollection(LinkedHashSet::new));

    assertThat(fromSchema).containsExactlyInAnyOrderElementsOf(fromCode);
  }

  // priorities is the one free-text key (a multi-line note), so it must be declared "text" rather
  // than the "string" every other String component maps to; zone stays a single-line string.
  @Test
  void importanceKeyKindsMatch() {
    Map<String, String> expected = new LinkedHashMap<>();
    for (RecordComponent component : ImportanceProperties.class.getRecordComponents()) {
      expected.put(IMPORTANCE_PREFIX + toKebab(component.getName()), kindFor(component.getType()));
    }
    expected.put(IMPORTANCE_PREFIX + "priorities", "text");

    assertThat(expected.get(IMPORTANCE_PREFIX + "zone")).isEqualTo("string");
    assertThat(expected.get(IMPORTANCE_PREFIX + "scheduler-enabled")).isEqualTo("bool");
    assertThat(schema.forScope("global"))
      .filteredOn(field -> field.key().startsWith(IMPORTANCE_PREFIX))
      .hasSize(expected.size())
      .allSatisfy(field ->
        assertThat(field.kind()).as(field.key()).isEqualTo(expected.get(field.key())));
    assertThat(schema.find("importance.priorities")).get().extracting(ConfigField::kind).isEqualTo("text");
    assertThat(schema.find("importance.zone")).get().extracting(ConfigField::kind).isEqualTo("string");
    assertThat(schema.find("importance.deadline-days")).get().extracting(ConfigField::kind).isEqualTo("int");
  }

  @Test
  void sleepKeyKindsMatchTheirDeclaredJavaTypes() {
    Map<String, String> expected = new LinkedHashMap<>();
    for (RecordComponent component : SleepProperties.class.getRecordComponents()) {
      expected.put(SLEEP_PREFIX + toKebab(component.getName()), kindFor(component.getType()));
    }

    assertThat(schema.forScope("global"))
      .filteredOn(field -> field.key().startsWith(SLEEP_PREFIX))
      .allSatisfy(field ->
        assertThat(field.kind()).as(field.key()).isEqualTo(expected.get(field.key())));
  }

  // The kinds drive both GlobalConfigService's validation and the control the console renders, so a
  // numeric property declared "string" would accept "banana" and write it to the file the daemon
  // boots from.
  @Test
  void traceKeyKindsMatchTheirDeclaredJavaTypes() {
    Map<String, String> expected = new LinkedHashMap<>();
    for (RecordComponent component : TraceProperties.class.getRecordComponents()) {
      expected.put(TRACE_PREFIX + toKebab(component.getName()), kindFor(component.getType()));
    }

    assertThat(schema.forScope("global"))
      .filteredOn(field -> field.key().startsWith(TRACE_PREFIX))
      .allSatisfy(field ->
        assertThat(field.kind()).as(field.key()).isEqualTo(expected.get(field.key())));
  }

  /** The console kind each Java type must be declared as. */
  private static String kindFor(Class<?> type) {
    if (type == boolean.class) {
      return "bool";
    }
    if (type == int.class || type == long.class) {
      return "int";
    }
    if (type == double.class) {
      return "double";
    }
    // A List<String> binds from the comma-separated form a properties file can hold.
    return "string";
  }

  @Test
  void everyGlobalKeyHasAShippedDefault() throws Exception {
    java.util.Properties shipped = org.springframework.core.io.support.PropertiesLoaderUtils
      .loadProperties(new org.springframework.core.io.ClassPathResource("application.properties"));
    // The console shows each global key's shipped value; a key missing from application.properties
    // would have no default to show or to reset to.
    assertThat(schema.forScope("global"))
      .filteredOn(field -> !"secret".equals(field.kind()))
      .allSatisfy(field -> assertThat(shipped.getProperty(field.key())).as(field.key()).isNotNull());
  }

  @Test
  void everyFieldDeclaresAKnownScopeTierAndKind() {
    assertThat(schema.all()).isNotEmpty();
    assertThat(schema.all()).allSatisfy(field -> {
      assertThat(field.scope()).isIn("profile", "global");
      assertThat(field.tier()).isIn("live", "restart", "locked");
      assertThat(field.kind()).isIn("weight", "int", "double", "bool", "enum", "string", "text", "secret");
      assertThat(field.label()).isNotBlank();
      if ("enum".equals(field.kind())) {
        assertThat(field.options()).isNotEmpty();
      }
    });
  }

  @Test
  void profileFieldsAreAlwaysLiveBecauseTheResolverInvalidatesOnWrite() {
    assertThat(schema.forScope("profile")).allSatisfy(
      field -> assertThat(field.tier()).isEqualTo("live"));
  }

  @Test
  void embeddingDimensionAndDatabasePathAreLocked() {
    assertThat(schema.find("pieria.model.embedding-dimension"))
      .get().extracting(ConfigField::tier).isEqualTo("locked");
    assertThat(schema.find("pieria.db.path"))
      .get().extracting(ConfigField::tier).isEqualTo("locked");
  }

  @Test
  void noGlobalFieldClaimsToApplyWithoutARestart() {
    // spring.config.import reads pieria.properties at startup and never again, so a global key
    // cannot take effect until the daemon restarts. A "live" global tier would tell the operator
    // their change was already in force when it was not. Per-profile keys are genuinely live —
    // EffectiveConfigResolver invalidates its cache on write — which is why they keep that tier.
    assertThat(schema.forScope("global")).allSatisfy(
      field -> assertThat(field.tier()).isIn("restart", "locked"));
  }

  // The global scope has no DaemonOverrides to check against, so a mistyped global key would write
  // to pieria.properties and bind to nothing — silently. Only the rerank subset of
  // PieriaProperties.Retrieval is globally editable, so this asserts a subset, not equality.
  @Test
  void globalRetrievalKeysExistOnPieriaPropertiesRetrieval() {
    Set<String> fromCode = kebabComponentNames(PieriaProperties.Retrieval.class)
      .stream()
      .map(name -> RETRIEVAL_PREFIX + name)
      .collect(Collectors.toCollection(LinkedHashSet::new));

    Set<String> fromSchema = schema.forScope("global").stream()
      .map(ConfigField::key)
      .filter(key -> key.startsWith(RETRIEVAL_PREFIX))
      .collect(Collectors.toCollection(LinkedHashSet::new));

    assertThat(fromSchema).isNotEmpty().isSubsetOf(fromCode);
  }

  @Test
  void everyRerankKnobIsEditableAtBothScopes() {
    Set<String> suffixes = Set.of("rerank-enabled", "rerank-semantic-weight", "rerank-model-enabled",
      "rerank-window", "rerank-snippet-chars", "rerank-timeout-ms");

    Set<String> profileKeys = schema.forScope("profile").stream()
      .map(ConfigField::key).collect(Collectors.toSet());
    Set<String> globalKeys = schema.forScope("global").stream()
      .map(ConfigField::key).collect(Collectors.toSet());

    suffixes.forEach(suffix -> {
      assertThat(profileKeys).contains("retrieval." + suffix);
      assertThat(globalKeys).contains(RETRIEVAL_PREFIX + suffix);
    });
  }

  @Test
  void rerankFieldsAreGroupedUnderTheirOwnSectionAtBothScopes() {
    assertThat(schema.forScope("profile").stream()
      .filter(f -> f.key().startsWith("retrieval.rerank-"))
      .map(ConfigField::section)).allMatch("rerank"::equals);
    assertThat(schema.forScope("global").stream()
      .filter(f -> f.key().startsWith(RETRIEVAL_PREFIX + "rerank-"))
      .map(ConfigField::section)).allMatch("rerank"::equals);
  }

  // The blend knob must not be named weight-* : channel-mix.js selects fusion channels with
  // key.indexOf("retrieval.weight-") === 0, and a weight-prefixed key would render a non-channel
  // in the channel mix bar and its legend.
  @Test
  void theBlendKnobIsNotNamedLikeAChannelWeight() {
    assertThat(schema.forScope("profile").stream().map(ConfigField::key))
      .noneMatch(key -> key.startsWith("retrieval.weight-") && key.contains("rerank"));
  }

  private static Set<String> kebabComponentNames(Class<? extends Record> type) {
    Set<String> names = new LinkedHashSet<>();
    for (RecordComponent component : type.getRecordComponents()) {
      names.add(toKebab(component.getName()));
    }
    return names;
  }

  private static String toKebab(String camel) {
    StringBuilder sb = new StringBuilder(camel.length() + 4);
    for (char character : camel.toCharArray()) {
      if (Character.isUpperCase(character)) {
        sb.append('-').append(Character.toLowerCase(character));
      } else {
        sb.append(character);
      }
    }
    return sb.toString().toLowerCase(Locale.ROOT);
  }
}
