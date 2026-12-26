import { profilePath, query, request } from './client';
import type { Citation } from './documents';
import type { MemoryOrigin } from './types';

/** One assertion of a conflict, as it reads at the requested time. */
export interface ConflictSide {
  memoryId: string;
  revisionId: string;
  type: string;
  excerpt: string;
  origin: MemoryOrigin | null;
  citation: Citation | null;
  validFrom: string | null;
  validTo: string | null;
}

export interface ConflictVersion {
  id: string;
  action: 'open' | 'explain' | 'reopen';
  author: string;
  reason: string;
  explanation: string | null;
  recordedFrom: string;
  recordedTo: string | null;
}

/** Two assertions a person reported as disagreeing. Neither is preferred. */
export interface Conflict {
  id: string;
  /** The space that owns the conflict; it can be explained or reopened only there. */
  profile: string;
  state: 'open' | 'explained';
  version: ConflictVersion;
  left: ConflictSide;
  right: ConflictSide;
  /** Every version, oldest first; present only when one conflict is read. */
  versions?: ConflictVersion[];
}

/** An open conflict attached to recalled or generated material, and the memories in it that it touches. */
export interface ConflictNotice {
  memoryIds: string[];
  conflict: Conflict;
}

export interface ConflictList {
  conflicts: Conflict[];
  nextCursor: string | null;
}

export interface ConflictListParams {
  state?: 'open' | 'explained' | 'all';
  memory?: string;
  asOf?: string | null;
  knownAsOf?: string | null;
  limit?: number;
  cursor?: string;
}

export const MAX_CONFLICT_TEXT = 1000;

const path = (profile: string, id: string, action = '') => profilePath(profile, `/conflicts/${encodeURIComponent(id)}${action}`);

export function listConflicts(profile: string, params: ConflictListParams, signal?: AbortSignal): Promise<ConflictList> {
  return request<ConflictList>(profilePath(profile, `/conflicts${query({ ...params })}`), { signal });
}

export function getConflict(profile: string, id: string, at: { asOf?: string | null; knownAsOf?: string | null } = {}, signal?: AbortSignal): Promise<Conflict> {
  return request<Conflict>(`${path(profile, id)}${query(at)}`, { signal });
}

/** Records the pair, or returns the conflict already recorded for it in either order. */
export function openConflict(profile: string, body: { leftRevisionId: string; rightRevisionId: string; reason: string }): Promise<Conflict> {
  return request<Conflict>(profilePath(profile, '/conflicts'), { method: 'POST', json: body });
}

/** 409 when `expectedVersionId` is no longer the current version. */
export function explainConflict(profile: string, id: string, body: { expectedVersionId: string; explanation: string }): Promise<Conflict> {
  return request<Conflict>(path(profile, id, '/explain'), { method: 'POST', json: body });
}

export function reopenConflict(profile: string, id: string, body: { expectedVersionId: string; reason: string }): Promise<Conflict> {
  return request<Conflict>(path(profile, id, '/reopen'), { method: 'POST', json: body });
}
