import { profilePath, request } from './client';
import type { Citation } from './documents';
import type { RecallRequest, RecallResponse } from './recall';

export const DEFAULT_CONTEXT_BUDGET = 1500;
export const MAX_CONTEXT_BUDGET = 16384;

type ContextRequest = Pick<RecallRequest, 'query' | 'asOf' | 'knownAsOf'> & { tokenBudget: number };

export interface ContextPiece {
  handle: string;
  owner: string;
  reason: string;
  citation?: Citation | null;
  tokens: number;
}

export interface ContextResponse {
  text: string;
  tokens: number;
  tokenBudget: number;
  tokenizer: string;
  temporal: NonNullable<RecallResponse['temporal']>;
  pieces: ContextPiece[];
  omissions: { handle: string; tokens: number; reason: string }[];
  omissionsTruncated: boolean;
}

export function getContext(profile: string, body: ContextRequest, signal: AbortSignal) {
  return request<ContextResponse>(profilePath(profile, '/context'), { method: 'POST', json: body, signal });
}

export function expandContext(profile: string, handle: string, tokenBudget: number, signal: AbortSignal) {
  return request<ContextResponse>(profilePath(profile, '/context/expand'), {
    method: 'POST', json: { handle, tokenBudget }, signal
  });
}
