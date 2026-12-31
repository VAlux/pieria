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

/** A link worth making between a memory and code its text names. */
export interface Suggestion {
  memoryId: string;
  revisionId: string;
  memory: string;
  target: DependencyTarget;
  /** What the target holds; accepting names it, so nobody accepts an unseen change. */
  fingerprint: string;
}

export function listSuggestions(profile: string, cursor?: string, signal?: AbortSignal): Promise<{ suggestions: Suggestion[]; nextCursor: string | null }> {
  return request(profilePath(profile, `/dependencies/suggestions${query({ cursor })}`), { signal });
}

const BULK = 200;
const batches = (suggestions: Suggestion[]) => Array.from({ length: Math.ceil(suggestions.length / BULK) }, (_, i) => ({
  items: suggestions.slice(i * BULK, (i + 1) * BULK).map(s => ({ revisionId: s.revisionId, target: s.target.ref, fingerprint: s.fingerprint }))
}));

/** One outcome per suggestion, in order; a stale one changed since it was shown and was not linked. */
export async function acceptSuggestions(profile: string, suggestions: Suggestion[]): Promise<{ outcomes: ('linked' | 'exists' | 'stale')[] }> {
  const outcomes: ('linked' | 'exists' | 'stale')[] = [];
  for (const json of batches(suggestions)) {
    outcomes.push(...(await request<{ outcomes: typeof outcomes }>(profilePath(profile, '/dependencies'), { method: 'POST', json })).outcomes);
  }
  return { outcomes };
}

/** Each stays away until its memory is corrected. */
export async function dismissSuggestions(profile: string, suggestions: Suggestion[]): Promise<void> {
  for (const json of batches(suggestions)) await request(profilePath(profile, '/dependencies/dismissals'), { method: 'POST', json });
}

/** A folder a person tied a memory to: it is offered for any work under it. */
export interface FolderLink {
  id: string;
  memoryId: string;
  repositoryId: string;
  path: string;
  linkedAt: string;
}

export function memoryFolders(profile: string, memory: string, at: At, signal?: AbortSignal): Promise<{ folders: FolderLink[] }> {
  return request(profilePath(profile, `/memories/${encodeURIComponent(memory)}/folders${query({ ...at })}`), { signal });
}

/** `repositoryId` is needed only when several checkouts hold the folder; the daemon answers 409 then. */
export function attachFolder(profile: string, memory: string, body: { revisionId: string; path: string; repositoryId?: string }): Promise<FolderLink> {
  return request<FolderLink>(profilePath(profile, `/memories/${encodeURIComponent(memory)}/folders`), { method: 'POST', json: body });
}

export function detachFolder(profile: string, id: string): Promise<void> {
  return request(profilePath(profile, `/folders/${encodeURIComponent(id)}`), { method: 'DELETE' });
}

/** The checkouts a space scanned. */
export function codeRepositories(profile: string, signal?: AbortSignal): Promise<{ repositories: { repositoryId: string; root: string }[] }> {
  return request(profilePath(profile, '/code/repositories'), { signal });
}
