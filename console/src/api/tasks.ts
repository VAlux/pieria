import { query, request } from './client';

export type TaskStatus = 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED';

export interface TaskLane {
  name: string;
  state: 'QUEUED' | 'RUNNING' | 'WAITING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | string;
  phase: string | null;
  done: number;
  total: number;
  phaseStartedAtEpochMs: number;
}

export interface TaskSummary {
  id: string;
  kind: string;
  profile: string;
  status: TaskStatus;
  lanes: TaskLane[];
  startedAtEpochMs: number;
  errorKind: string | null;
  errorMessage: string | null;
  finishedAtEpochMs?: number;
  durationMs?: number;
  resultSummary?: string | null;
  retryable?: boolean;
}

export async function listTasks(profile?: string | null, signal?: AbortSignal): Promise<TaskSummary[]> {
  const result = await request<{ tasks: TaskSummary[] }>(`/v1/tasks${query({ profile: profile ?? undefined })}`, { signal });
  return result?.tasks ?? [];
}

export function cancelTask(id: string): Promise<unknown> {
  return request(`/v1/tasks/${encodeURIComponent(id)}`, { method: 'DELETE' });
}

export function retryTask(id: string): Promise<{ taskId: string }> {
  return request<{ taskId: string }>(`/v1/tasks/${encodeURIComponent(id)}/retry`, { method: 'POST', json: {} });
}

export function retryFailedTasks(ids: string[]): Promise<{ retried: number }> {
  return request<{ retried: number }>('/v1/tasks/retry-failed', { method: 'POST', json: ids });
}

/** One task's state; `result` is the task's payload once it has succeeded. */
export interface TaskState {
  status: TaskStatus;
  result: Record<string, unknown> | null;
  errorKind: string | null;
  errorMessage: string | null;
}

export function getTask(id: string, signal?: AbortSignal): Promise<TaskState> {
  return request<TaskState>(`/v1/tasks/${encodeURIComponent(id)}`, { signal });
}
