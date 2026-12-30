package dev.alvo.pieria.config;

/**
 * The effective configuration for one profile: the global {@link PieriaProperties} values with the
 * profile's stored overrides applied. Reuses the {@code PieriaProperties} nested records so
 * consumers are drop-in; the process-global fields of {@code Ingestion} (outbox/vectorization)
 * always carry the global values — only the request-time tuning is per-profile.
 */
public record ResolvedConfig(
  PieriaProperties.Ingestion ingestion,
  PieriaProperties.Retrieval retrieval, WikiProperties wiki, SleepProperties sleep,
  ImportanceProperties importance, boolean usage) {
  public ResolvedConfig(PieriaProperties.Ingestion ingestion, PieriaProperties.Retrieval retrieval) {
    this(ingestion,retrieval,WikiProperties.DEFAULT,SleepProperties.DEFAULT,ImportanceProperties.DEFAULT,false);
  }

  public ResolvedConfig(PieriaProperties.Ingestion ingestion, PieriaProperties.Retrieval retrieval,
                        WikiProperties wiki) {
    this(ingestion,retrieval,wiki,SleepProperties.DEFAULT,ImportanceProperties.DEFAULT,false);
  }

  public ResolvedConfig(PieriaProperties.Ingestion ingestion, PieriaProperties.Retrieval retrieval,
                        WikiProperties wiki, SleepProperties sleep) {
    this(ingestion,retrieval,wiki,sleep,ImportanceProperties.DEFAULT,false);
  }
}
