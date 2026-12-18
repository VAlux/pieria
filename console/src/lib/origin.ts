import type { DerivedSource, MemoryOrigin } from '../api/types';

/** `trust · harvester · externalId`, plus ` · url` when the origin has one. */
export function originLabel(origin: MemoryOrigin): string {
  return [origin.trust, origin.harvester, origin.externalId || origin.sourceId, origin.url].filter(Boolean).join(' · ');
}

/** `trust · harvester · sourceId`: a source a derived memory (a cluster) was built from. */
export function derivedLabel(source: DerivedSource): string {
  return [source.trust, source.harvester, source.sourceId].filter(Boolean).join(' · ');
}
