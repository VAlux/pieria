package dev.alvo.pieria.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Drop-in documents: the size limit, how spreadsheets are split, link fetching and the background
 * worker.
 *
 * @param maxFileBytes           largest accepted file, and the largest page a link may download
 * @param spreadsheetRowsPerPart data rows of a spreadsheet sheet in one part
 * @param fetchTimeout           how long a link fetch may take overall
 * @param pollMs                 worker poll interval
 * @param schedulerEnabled       whether the background worker runs at all
 * @param allowLoopbackFetch     lets a link point at this machine; undocumented, set by tests only
 */
@ConfigurationProperties(prefix = "pieria.documents")
public record DocumentProperties(
  @DefaultValue("26214400") long maxFileBytes,
  @DefaultValue("50") int spreadsheetRowsPerPart,
  @DefaultValue("PT30S") Duration fetchTimeout,
  @DefaultValue("2000") long pollMs,
  @DefaultValue("true") boolean schedulerEnabled,
  @DefaultValue("false") boolean allowLoopbackFetch) {
}
