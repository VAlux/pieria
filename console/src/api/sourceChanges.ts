import { profilePath, query, request } from './client';

export type SourceChangeState = 'new' | 'changed' | 'reprocessed' | 'converged' | 'disputed' | 'gone';

export interface SourceChange {
  id: string;
  sourceId: string;
  item: string;
  /** The turn or document part that changed; empty for the whole item. */
  part: string;
  state: SourceChangeState;
  /** Whether a person still has to decide. */
  pending: boolean;
  /** How many versions of the source this covers. */
  updates: number;
  recordedAt: string;
  updatedAt: string;
  resolution?: 'keep' | 'revise' | 'flag' | 'converged' | 'withdrawn' | 'source_removed';
  memoryId?: string;
}

export interface SourceStatement {
  memoryId: string;
  revisionId: string;
  content: string;
  date: string | null;
  holds: boolean;
}

export interface SourceComparison {
  change: SourceChange;
  previous: SourceStatement[];
  /** False when the source's earlier words were forgotten. */
  previousAvailable: boolean;
  latest: SourceStatement[];
  /** The person's correction, when the change is about one. */
  current?: SourceStatement;
  url?: string;
  /** Names this exact comparison. Absent once decided. */
  version?: string;
}

export interface SourceDecision {
  action: 'keep' | 'revise' | 'flag';
  text?: string;
  statementRevision?: string;
  version: string;
}

/** `pending` counts everything that waits, however old; the rest count since the asked instant. */
export interface SourceChangeCounts {
  sourceId: string;
  added: number;
  changed: number;
  disputed: number;
  gone: number;
  itemsDeleted: number;
  pending: number;
}

export const MAX_DECISION_TEXT = 4000;

const path = (profile: string, rest = '') => profilePath(profile, `/source-changes${rest}`);
const post = (profile: string, id: string, action: string, json: unknown) => ({ url: path(profile, `/${encodeURIComponent(id)}/${action}`), init: { method: 'POST', json } });

/** What waits for a decision first, then the newest. */
export function listSourceChanges(profile: string, params: { source?: string; pending?: boolean; from?: string; cursor?: string; limit?: number },
  signal?: AbortSignal): Promise<{ changes: SourceChange[]; nextCursor: string | null }> {
  return request(path(profile, query({ ...params, pending: params.pending === undefined ? undefined : String(params.pending) })), { signal });
}

export function sourceChangeCounts(profile: string, since: string, signal?: AbortSignal): Promise<SourceChangeCounts[]> {
  return request(path(profile, `/counts${query({ since })}`), { signal });
}

export function compareSourceChange(profile: string, id: string, signal?: AbortSignal): Promise<SourceComparison> {
  return request(path(profile, `/${encodeURIComponent(id)}`), { signal });
}

/** Writes nothing. 409 when the comparison is no longer as shown. */
export function previewSourceChange(profile: string, id: string, decision: SourceDecision): Promise<{ action: string; effects: string[]; previewToken: string }> {
  const { url, init } = post(profile, id, 'preview', decision);
  return request(url, init);
}

export function applySourceChange(profile: string, id: string, decision: SourceDecision & { previewToken: string }): Promise<{ action: string; memoryId: string }> {
  const { url, init } = post(profile, id, 'apply', decision);
  return request(url, init);
}
