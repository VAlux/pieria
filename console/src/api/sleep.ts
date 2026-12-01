import { ApiError, profilePath, query, request } from './client';

export interface SleepRun {
  id: string;
  trigger: string;
  taskId: string | null;
  startedAt: string;
  finishedAt: string | null;
  state: string;
  limitApplied: number | null;
  memoriesSlept: number;
  wokeEarly: boolean;
  stages: unknown;
  result: unknown;
  error: string | null;
}

export interface SleepStatus {
  neverSlept: number;
  neverSleptCounted: number;
  autoEnabled: boolean;
  budget: number;
  due: boolean;
  notDueReason: string | null;
  lastRun: SleepRun | null;
}

export interface StartedSleep {
  taskId: string;
  alreadyRunning: boolean;
}

export function sleepStatus(profile: string, signal?: AbortSignal): Promise<SleepStatus> {
  return request<SleepStatus>(profilePath(profile, '/sleep'), { signal });
}

/** Starts a sleep. A sleep that is already running answers 409 with its task; that is a result, not a failure. */
export async function startSleep(profile: string, limit?: number): Promise<StartedSleep> {
  try {
    return await request<StartedSleep>(profilePath(profile, `/sleep/async${query({ limit })}`), { method: 'POST' });
  } catch (error) {
    if (error instanceof ApiError && error.status === 409) return error.body as StartedSleep;
    throw error;
  }
}
