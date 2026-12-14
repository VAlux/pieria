import { request } from './client';

/** Mirrors of the daemon's `/v1/models` DTOs (ModelSlotsController). Instants are ISO strings. */

export type SlotName = 'small' | 'big' | 'embedding';
export type SlotRole = 'primary' | 'fallback';
export const SLOT_NAMES: readonly SlotName[] = ['small', 'big', 'embedding'];

/** Which model produced a stored asset or an answer: the slot, the role in it, the provider's name and the model. */
export interface GeneratedBy {
  slot: string;
  role: SlotRole | string;
  provider: string;
  model: string;
}

/** A saved provider. The API key is write-only: responses say only whether one is saved. */
export interface Provider {
  id: string;
  name: string;
  dialect: 'openai' | 'azure' | string;
  baseUrl: string;
  hasApiKey: boolean;
  apiVersion: string | null;
  maxConcurrentCalls: number;
  /** Assignments using it, e.g. "small primary" or "embedding primary (pending)". */
  usedBy: string[];
}

/**
 * Body of a provider create or update. On an update an empty key keeps the saved one while the base
 * URL keeps its root; a null limit keeps the saved limit (or takes the default on create).
 */
export interface ProviderBody {
  name: string;
  dialect: string;
  baseUrl: string;
  apiKey?: string | null;
  apiVersion?: string | null;
  maxConcurrentCalls?: number | null;
}

export interface Assignment {
  providerId: string;
  providerName: string;
  model: string;
  disabledEffort: string | null;
  enabledEffort: string | null;
  inputPricePerMillion: number;
  outputPricePerMillion: number;
  /** Recorded vector width; embedding slot only. */
  embeddingDimension: number | null;
}

export interface SlotView {
  slot: SlotName;
  primary: Assignment;
  fallback: Assignment | null;
  /** Embedding changes saved for the next restart. */
  pendingPrimary: Assignment | null;
  pendingFallback: Assignment | null;
  /** "fallback" only while the cooldown lasts. */
  serving: SlotRole;
  since: string | null;
  cooldownUntil: string | null;
  lastSwitchReason: string | null;
}

/**
 * One member, replacing the saved one in full: efforts and prices left out revert to the defaults,
 * so an edit sends the member's current values for the fields the user did not change.
 */
export interface AssignmentBody {
  providerId: string;
  model: string;
  disabledEffort?: string | null;
  enabledEffort?: string | null;
  inputPricePerMillion?: number | null;
  outputPricePerMillion?: number | null;
}

/** A null primary or fallback keeps the saved one. */
export interface SlotBody {
  primary?: AssignmentBody | null;
  fallback?: AssignmentBody | null;
  clearFallback?: boolean;
  acknowledgeReembed?: boolean;
}

export interface SlotUpdate {
  slot: SlotView;
  restartRequired: boolean;
}

/** `providerId` alone tests a saved provider, `draft` alone a new one, both an unsaved edit of a saved one. */
export interface ModelTestBody {
  providerId?: string | null;
  draft?: ProviderBody | null;
  slot: SlotName;
  model: string;
}

export interface ModelTestResult {
  tier: SlotName;
  model: string;
  reachable: boolean;
  latencyMs: number;
  errorKind?: string | null;
  error?: string | null;
  embeddingDimensions?: number | null;
  dimensionMatches?: boolean | null;
}

const providerPath = (id: string) => `/v1/models/providers/${encodeURIComponent(id)}`;

export function listProviders(signal?: AbortSignal): Promise<Provider[]> {
  return request<Provider[]>('/v1/models/providers', { signal });
}

export function createProvider(body: ProviderBody): Promise<Provider> {
  return request<Provider>('/v1/models/providers', { method: 'POST', json: body });
}

export function updateProvider(id: string, body: ProviderBody): Promise<Provider> {
  return request<Provider>(providerPath(id), { method: 'PUT', json: body });
}

/** 409 `provider_in_use` with the `slots` that still use it. */
export function deleteProvider(id: string): Promise<void> {
  return request<void>(providerPath(id), { method: 'DELETE' });
}

/** The models the provider reports, for pickers that still allow free text. */
export function listProviderModels(id: string, signal?: AbortSignal): Promise<string[]> {
  return request<string[]>(`${providerPath(id)}/models`, { signal });
}

export async function getSlots(signal?: AbortSignal): Promise<SlotView[]> {
  const result = await request<{ slots: SlotView[] }>('/v1/models/slots', { signal });
  return result?.slots ?? [];
}

export function setSlot(slot: SlotName, body: SlotBody): Promise<SlotUpdate> {
  return request<SlotUpdate>(`/v1/models/slots/${encodeURIComponent(slot)}`, { method: 'PUT', json: body });
}

export function testModel(body: ModelTestBody): Promise<ModelTestResult> {
  return request<ModelTestResult>('/v1/models/test', { method: 'POST', json: body });
}

/** "local-ollama · gemma4:12b-mlx (fallback)": the role shows only for a fallback, which is the case to notice. */
export function generatedByLabel(by: GeneratedBy): string {
  return `${by.provider} · ${by.model}${by.role === 'fallback' ? ' (fallback)' : ''}`;
}
