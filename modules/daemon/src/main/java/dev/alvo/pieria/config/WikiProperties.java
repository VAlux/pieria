package dev.alvo.pieria.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix="pieria.wiki")
public record WikiProperties(@DefaultValue("false") boolean enabled,
    @DefaultValue("5") int minPageSupport, @DefaultValue("200") int maxPages,
    @DefaultValue("20") int articlesPerRun, @DefaultValue("12000") int inputTokens,
    @DefaultValue("3000") int outputTokens, @DefaultValue("300") int timeoutSeconds,
    @DefaultValue("0.2") double outlineDrift, @DefaultValue("30") int recallLimit) {
  public static final WikiProperties DEFAULT = new WikiProperties(false,5,200,20,12000,3000,300,0.2,30);
  private static <T> T value(T o,T base) { return o==null?base:o; }
  public WikiProperties overlay(dev.alvo.pieria.config.model.DaemonOverrides.Wiki o) {
    if(o==null) return this;
    return new WikiProperties(value(o.enabled(),enabled),value(o.minPageSupport(),minPageSupport),
      value(o.maxPages(),maxPages),value(o.articlesPerRun(),articlesPerRun),inputTokens,outputTokens,
      timeoutSeconds,outlineDrift,recallLimit);
  }
  public dev.alvo.pieria.config.model.DaemonOverrides.Wiki overrides() {
    return new dev.alvo.pieria.config.model.DaemonOverrides.Wiki(enabled,minPageSupport,maxPages,articlesPerRun);
  }
  public WikiProperties {
    if (minPageSupport<2 || maxPages<1 || articlesPerRun<0 || inputTokens<1000 || outputTokens<256
        || timeoutSeconds<1 || recallLimit<1 || !(outlineDrift>0 && outlineDrift<=1))
      throw new IllegalArgumentException("Invalid wiki budget");
  }
}
