import type { Citation } from './documents';
import type { GeneratedBy } from './models';
import { profilePath, query, request } from './client';

export type Importance = 'high' | 'normal' | 'low';
export type SetBy = 'model' | 'rule' | 'person';
export type AnchorKind = 'deadline' | 'scheduled' | 'none';
export type AnchorStatus = 'resolved' | 'unresolved' | 'none';
export type AnchorPrecision = 'datetime' | 'day' | 'week' | 'weekend' | 'month' | 'year';

export interface AnchorView {
  kind: AnchorKind;
  status: AnchorStatus;
  value: string | null;
  precision: AnchorPrecision | null;
  phrase: string | null;
  setBy: SetBy;
}

export interface NowItem {
  memoryId: string;
  content: string;
  type: string;
  profile: string;
  sourceLabel: string | null;
  importance: Importance;
  importanceSetBy: SetBy;
  anchor: AnchorView | null;
  urgency: string | null;
  urgent: boolean;
  days: number | null;
  reason: string | null;
  pinned: boolean;
  dismissed: boolean;
  statedAt: string | null;
  citation?: Citation | null;
  /** The model that assessed the memory; null when a rule did or none has yet. */
  generatedBy?: GeneratedBy | null;
  /** Present, and true, when an open conflict touches the memory. */
  disputed?: boolean;
}

export interface NowGroup {
  group: number;
  title: string;
  count: number;
  items: NowItem[];
  nextCursor: string | null;
}

export interface NowResponse {
  asOf: string;
  multiSpace: boolean;
  waiting: number;
  failed: number;
  groups: NowGroup[];
}

export interface NowParams {
  asOf?: string;
  group?: number;
  limit?: number;
  cursor?: string;
  includeDismissed?: boolean;
}

export interface AssessmentStatus {
  queued: number;
  failed: number;
  assessable: number;
  lastAssessedAt: string | null;
  runningTaskId: string | null;
}

export interface Reassess {
  taskId: string;
  alreadyRunning: boolean;
  requeued: number;
}

/** A partial correction: a field left out stays as it is, `null` clears the person's override. */
export type AttentionPatch = Partial<{
  importance: Importance | null;
  anchor: { kind: 'none' } | { kind: 'deadline' | 'scheduled'; value: string } | null;
  pinned: boolean;
  dismissed: boolean;
}>;

export function getNow(profile: string, params: NowParams, signal?: AbortSignal): Promise<NowResponse> {
  return request<NowResponse>(profilePath(profile, `/now${query({ ...params })}`), { signal });
}

export function correctAttention(profile: string, memoryId: string, patch: AttentionPatch): Promise<NowItem> {
  return request<NowItem>(profilePath(profile, `/memories/${encodeURIComponent(memoryId)}/attention`), { method: 'PUT', json: patch });
}

export function assessmentStatus(profile: string, signal?: AbortSignal): Promise<AssessmentStatus> {
  return request<AssessmentStatus>(profilePath(profile, '/assessment/status'), { signal });
}

export function reassess(profile: string): Promise<Reassess> {
  return request<Reassess>(profilePath(profile, '/assessment/reassess'), { method: 'POST' });
}

/** `2026-10-01` → `2026-10-01T23:59:59+02:00`: the end of that day with the browser's offset on that date. */
export function asOfForDay(day: string): string {
  const [y, m, d] = day.split('-').map(Number);
  const offset = -new Date(y, m - 1, d, 23, 59, 59).getTimezoneOffset();
  const abs = Math.abs(offset);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${day}T23:59:59${offset < 0 ? '-' : '+'}${pad(Math.floor(abs / 60))}:${pad(abs % 60)}`;
}

/** Today's date in the browser's time zone, as `YYYY-MM-DD`. */
export function today(): string {
  const now = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;
}
