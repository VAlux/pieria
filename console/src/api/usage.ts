import { profilePath, query, request, send } from './client';

export type UsageSignal = 'mentioned' | 'applied';

/** Unique pairs of a run and a memory version. Divide only by the runs that could have reported. */
export interface UsageCounts {
  delivered: number;
  partial: number;
  opened: number;
  mentionReporting: number;
  mentioned: number;
  applyReporting: number;
  applied: number;
  inspected: number;
}

export type UsageActor = 'person' | 'agent';

export interface Usage {
  enabled: boolean;
  since?: string;
  days: number;
  dropped: number;
  totals: { actor: UsageActor; counts: UsageCounts }[];
  cohorts: { day: string; client: string; actor: UsageActor; counts: UsageCounts }[];
  versions: { memoryId: string; revisionId: string; excerpt: string; current: boolean; actor: UsageActor; counts: UsageCounts }[];
  versionsTruncated: boolean;
}

export function readUsage(profile: string, days: number, signal?: AbortSignal) {
  return request<Usage>(profilePath(profile, `/usage${query({ days })}`), { signal });
}

export async function clearUsage(profile: string) {
  await send(profilePath(profile, '/usage'), { method: 'DELETE' });
}

export async function confirmDelivery(profile: string, deliveryId: string) {
  await send(profilePath(profile, `/context/deliveries/${encodeURIComponent(deliveryId)}/ack`), { method: 'POST' });
}

export async function reportUsage(profile: string, receipt: string, handle: string, signal: UsageSignal) {
  await send(profilePath(profile, '/usage/events'), { method: 'POST', json: { receipt, events: [{ handle, signal }] } });
}
