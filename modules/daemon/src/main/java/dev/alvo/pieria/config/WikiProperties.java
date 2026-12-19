package dev.alvo.pieria.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix="pieria.wiki")
public record WikiProperties(@DefaultValue("false") boolean enabled,
    @DefaultValue("5") int minPageSupport, @DefaultValue("80") int maxPages,
    @DefaultValue("20") int articlesPerRun, @DefaultValue("12000") int inputTokens,
    @DefaultValue("3000") int outputTokens, @DefaultValue("300") int timeoutSeconds,
    @DefaultValue("0.2") double outlineDrift, @DefaultValue("30") int recallLimit,
    @DefaultValue("300") int curationCandidates, @DefaultValue("40") int curationBatch,
    @DefaultValue("30") int recurateDays) {
  public static final WikiProperties DEFAULT = new WikiProperties(false,5,80,20,12000,3000,300,0.2,30,300,40,30);
  private static <T> T value(T o,T base) { return o==null?base:o; }
  public WikiProperties overlay(dev.alvo.pieria.config.model.DaemonOverrides.Wiki o) {
    if(o==null) return this;
    return new WikiProperties(value(o.enabled(),enabled),value(o.minPageSupport(),minPageSupport),
      value(o.maxPages(),maxPages),value(o.articlesPerRun(),articlesPerRun),inputTokens,outputTokens,
      timeoutSeconds,outlineDrift,recallLimit,curationCandidates,curationBatch,recurateDays);
  }
  public dev.alvo.pieria.config.model.DaemonOverrides.Wiki overrides() {
    return new dev.alvo.pieria.config.model.DaemonOverrides.Wiki(enabled,minPageSupport,maxPages,articlesPerRun);
  }
  public WikiProperties {
    if (minPageSupport<2 || maxPages<1 || articlesPerRun<0 || inputTokens<1000 || outputTokens<256
        || timeoutSeconds<1 || recallLimit<1 || curationCandidates<1 || curationBatch<1 || curationBatch>100
        || recurateDays<1 || !(outlineDrift>0 && outlineDrift<=1))
      throw new IllegalArgumentException("Invalid wiki budget");
  }
}
