import type { ConflictNotice } from './conflicts';
import { profilePath, request } from './client';
import type { Dependency } from './freshness';
import type { GeneratedBy } from './models';
import type { Memory } from './types';

export type RecallMode = 'synthesized' | 'analyzed' | 'evidence';

export interface RecallRequest {
  query: string;
  limit?: number;
  mode?: RecallMode;
  debug?: boolean;
  asOf?: string | null;
  knownAsOf?: string | null;
}

export interface RecallTimings {
  retrieveMs: number;
  rerankMs: number;
  synthesizeMs: number;
  totalMs: number;
}

export interface RecallSource {
  memoryId: string;
  rank: number;
  channels: string[];
  /** Owning profile; set only on a recall that read sub-profiles too. */
  profile?: string;
}

export interface RecallResponse {
  answer: string | null;
  memories: Memory[];
  codeEvidence?: { src: string; srcPath: string; relation: string; dst: string; dstPath: string | null; confidence: string }[];
  debug?: {
    candidates: { id: string; score: number; source: string }[];
    channels: { channel: string; latencyMs: number; hits: number; failed: boolean }[];
  };
  temporal?: { asOf: string | null; knownAsOf: string | null; snapshotSequence: number; limitations: string[] };
  timings?: RecallTimings;
  sources?: RecallSource[];
  channels?: { channel: string; hits: number; latencyMs: number; failed: boolean }[];
  /** The model that wrote `answer`; absent when no synthesis ran. */
  answeredBy?: GeneratedBy | null;
  /** Open conflicts touching the returned memories; absent when there are none. */
  conflicts?: ConflictNotice[];
  /** What the returned memories rest on that changed since a person accepted it; absent when nothing did. */
  freshness?: Dependency[];
}

export interface RecallResult {
  response: RecallResponse;
  /** The audit request id the daemon recorded this call under. */
  requestId: string;
  /** The times the call asked for; null means now. */
  at: { asOf: string | null; knownAsOf: string | null };
}

function requestId(): string {
  return `console-${crypto.randomUUID()}`;
}

export async function recall(profile: string, body: RecallRequest, signal?: AbortSignal): Promise<RecallResult> {
  const id = requestId();
  const response = await request<RecallResponse>(profilePath(profile, '/recall'), {
    method: 'POST',
    json: body,
    signal,
    headers: { 'X-Pieria-Request-Id': id }
  });
  return { response, requestId: id, at: { asOf: body.asOf ?? null, knownAsOf: body.knownAsOf ?? null } };
}
