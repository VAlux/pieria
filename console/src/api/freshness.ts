import { profilePath, query, request } from './client';

export interface DependencyTarget {
  /** Opaque; names the target in requests. */
  ref: string;
  kind: 'code_file' | 'code_symbol' | 'harvest_item' | 'document_part' | 'assertion';
  label: string;
}

export type FreshnessState = 'needs_review' | 'source_missing' | 'unknown' | 'current';

/** Something a memory rests on. A state other than `current` does not say that the memory is wrong. */
export interface Dependency {
  id: string;
  /** The space that owns the link; it can be reviewed only there. */
  profile: string;
  memoryId: string;
  revisionId: string;
  memory: string;
  state: FreshnessState;
  reason: 'changed' | 'moved' | 'not_found' | 'ambiguous' | 'revised' | 'validity_changed' | 'no_longer_holds' | 'missing'
    | 'unreadable' | 'not_observed' | 'history' | 'unchanged';
  granularity: 'file' | 'symbol' | 'item' | 'part' | 'assertion';
  target: DependencyTarget;
  /** Where the target seems to have gone; a suggestion only. */
  movedTo?: DependencyTarget;
  versionId: string;
  observationId: string;
  linkedAt: string;
  checkedAt?: string;
}

export interface FreshnessList {
  dependencies: Dependency[];
  nextCursor: string | null;
}

interface At {
  asOf?: string | null;
  knownAsOf?: string | null;
}

/** The space's links that a person should look at, newest first. */
export function listFreshness(profile: string, params: { limit?: number; cursor?: string } = {}, signal?: AbortSignal): Promise<FreshnessList> {
  return request<FreshnessList>(profilePath(profile, `/freshness${query({ ...params })}`), { signal });
}

export function memoryDependencies(profile: string, memory: string, at: At, signal?: AbortSignal): Promise<{ dependencies: Dependency[] }> {
  return request(profilePath(profile, `/memories/${encodeURIComponent(memory)}/dependencies${query({ ...at })}`), { signal });
}

/** Matches for `q`; without it, what the memory itself points at. */
export function dependencyTargets(profile: string, params: { q?: string; memory: string }, signal?: AbortSignal): Promise<{ targets: DependencyTarget[] }> {
  return request(profilePath(profile, `/dependencies/targets${query({ ...params })}`), { signal });
}

export function attachDependency(profile: string, memory: string, body: { revisionId: string; target: string }): Promise<Dependency> {
  return request<Dependency>(profilePath(profile, `/memories/${encodeURIComponent(memory)}/dependencies`), { method: 'POST', json: body });
}

/** 409 when the link or its target is no longer as `shown`. Resolves to nothing after a detach. */
export function reviewDependency(shown: Dependency, action: 'confirm' | 'relink' | 'detach', target?: string): Promise<Dependency | undefined> {
  return request<Dependency | undefined>(profilePath(shown.profile, `/dependencies/${encodeURIComponent(shown.id)}/review`), {
    method: 'POST',
    json: { action, expectedVersionId: shown.versionId, expectedObservationId: shown.observationId, target }
  });
}
