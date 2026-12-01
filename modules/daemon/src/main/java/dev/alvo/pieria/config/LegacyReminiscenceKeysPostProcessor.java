package dev.alvo.pieria.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Carries the deprecated {@code pieria.reminiscence.*} tuning keys over to {@code pieria.sleep.*}
 * so an operator's existing {@code pieria.properties} keeps working after the rename.
 *
 * <p>For each legacy key that is set, the new key is contributed <em>unless</em> a property source
 * other than the packaged {@code application.properties} already defines it, so an explicit new key
 * always wins. The contributed source goes first, which lets a legacy value beat the packaged
 * default of the new key. Each legacy key logs one WARN, in a fixed order, naming the key to rename it
 * to in {@code pieria.properties}.
 */
public class LegacyReminiscenceKeysPostProcessor implements EnvironmentPostProcessor {

  static final String PROPERTY_SOURCE_NAME = "pieriaLegacyReminiscenceKeys";
  private static final Logger log = LoggerFactory.getLogger(LegacyReminiscenceKeysPostProcessor.class);
  private static final String LEGACY_PREFIX = "pieria.reminiscence.";
  private static final String NEW_PREFIX = "pieria.sleep.";

  /** Legacy suffix to new suffix, in the order the warnings are logged. */
  private static final Map<String, String> KEYS = keys();

  private static Map<String, String> keys() {
    Map<String, String> keys = new LinkedHashMap<>();
    keys.put("batch-size", "graph-batch-size");
    keys.put("batch-char-budget", "graph-batch-char-budget");
    keys.put("scan-page-size", "scan-page-size");
    keys.put("parallelism", "parallelism");
    return Collections.unmodifiableMap(keys);
  }

  @Override
  public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
    Map<String, Object> contributed = new LinkedHashMap<>();
    for (Map.Entry<String, String> key : KEYS.entrySet()) {
      String legacyKey = LEGACY_PREFIX + key.getKey();
      String newKey = NEW_PREFIX + key.getValue();
      String legacyValue = environment.getProperty(legacyKey);
      if (legacyValue == null) {
        continue;
      }
      log.warn("{} is deprecated; rename it to {} in pieria.properties", legacyKey, newKey);
      if (!definedOutsidePackagedDefaults(environment, newKey)) {
        contributed.put(newKey, legacyValue);
      }
    }
    if (!contributed.isEmpty()) {
      environment.getPropertySources().addFirst(new MapPropertySource(PROPERTY_SOURCE_NAME, contributed));
    }
  }

  private static boolean definedOutsidePackagedDefaults(ConfigurableEnvironment environment, String key) {
    for (PropertySource<?> source : environment.getPropertySources()) {
      if (!isPackagedDefaults(source) && source.containsProperty(key)) {
        return true;
      }
    }
    return false;
  }

  /** The {@code application.properties} shipped inside the daemon jar, not one on the file system. */
  private static boolean isPackagedDefaults(PropertySource<?> source) {
    String name = source.getName();
    return name.contains("class path resource [application.properties]")
      || name.contains("classpath:/application.properties");
  }
}
