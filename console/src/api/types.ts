/** Mirrors of the daemon DTOs in modules/shared api/{request,response}. Instants are ISO strings. */

import type { Citation } from './documents';
import type { SlotView } from './models';

export type MemoryType = 'fact' | 'event' | 'instruction' | 'task' | 'cluster';
export const MEMORY_TYPES = ['fact', 'event', 'instruction', 'task'] as const;

export interface ProfileSummary {
  name: string;
  createdAt: string | null;
  memoryCount: number;
  sessionCount?: number;
  lastMemoryAt?: string | null;
  /** The profile this one sits under; absent or null at top level. */
  parent?: string | null;
}

export interface HealthResponse {
  status: 'up' | 'degraded' | string;
  db?: string;
  modelProvider?: string;
}

export interface StatusResponse {
  status: string;
  databasePath?: string;
  backend: string;
  vectorSearch: boolean;
  /** Each slot's providers and models, and which member is serving. */
  slots: SlotView[];
  vectorizationOutboxDepth: number | null;
  host?: string;
  port?: number;
  apiVersion?: number;
  daemonVersion?: string;
  dockerMode?: boolean;
  restart?: { supported: boolean; mechanism: string | null };
}

export interface ProfileStats {
  name: string;
  createdAt: string | null;
  totalActive: number;
  byType: Record<string, number>;
  superseded: number;
  sessions: number;
  firstMemoryAt: string | null;
  lastMemoryAt: string | null;
  vectorizationBacklog: number | null;
  impact: {
    recalls: number;
    tokensSaved: number;
    tokensIngested: number;
    tokensStored: number;
    contextWindowTokens: number;
    pricePerMillionTokens: number;
  };
  /** Null until the profile has made a model call: a new or empty profile has no spend to show. */
  spend: {
    tiers: TierSpend[];
    totalPromptTokens: number;
    totalCompletionTokens: number;
    totalCostUsd: number;
    costAvailable: boolean;
  } | null;
  /** The profile this one sits under, or null at top level. Absent from an older daemon. */
  parent?: string | null;
  /** Profiles below this one, at any depth. */
  subProfiles?: number;
  /** Active memories here and in every sub-profile: what a recall on this profile reads. */
  subtreeActive?: number;
}

/** One model tier's spend, split by the model that served it. */
export interface TierSpend {
  tier: string;
  calls: number;
  promptTokens: number;
  completionTokens: number;
  costUsd: number;
  models: ModelSpend[];
}

/** One serving model's share of a tier, priced when each call was recorded. */
export interface ModelSpend {
  role: string;
  provider: string;
  model: string;
  calls: number;
  promptTokens: number;
  completionTokens: number;
  costUsd: number;
}

export interface TemporalValidity {
  assertionId: string;
  revisionId: string;
  validFrom: string | null;
  validTo: string | null;
  recordedFrom: string | null;
  recordedTo: string | null;
  statedAt: string | null;
  sourceOccurrence: string | null;
  factGroup: string | null;
  sourcePayload: string | null;
}

export interface Revision {
  assertionId: string;
  revisionId: string;
  memoryId: string;
  content: string;
  validFrom: string | null;
  validTo: string | null;
  statedAt: string | null;
  recordedFrom: string | null;
  recordedTo: string | null;
  corrects: string | null;
  sourceOccurrence: string | null;
  invalidated: boolean;
  factGroup: string | null;
  sourcePayload: string | null;
  conflictEvidence: string | null;
}

export interface MemoryOrigin {
  sourceId: string;
  harvester: string | null;
  externalId: string | null;
  url: string | null;
  trust: string | null;
}

/** One source a derived memory (a cluster) was built from. */
export interface DerivedSource {
  sourceId: string;
  harvester: string | null;
  trust: string | null;
}

export interface Memory {
  id: string;
  type: MemoryType;
  content: string;
  topicKey: string | null;
  sessionId: string | null;
  superseded: boolean;
  payload: string | null;
  createdAt: string | null;
  validity?: TemporalValidity[];
  assertions?: Revision[];
  origin?: MemoryOrigin | null;
  /** The sources a derived memory was built from; absent when it has none. */
  derivedFrom?: DerivedSource[];
  /** Owning profile; set only on a recall that read sub-profiles too. */
  profile?: string;
  /** When a sleep last consolidated this memory; absent until it has slept. */
  sleptAt?: string | null;
  sleepRunId?: string | null;
  /** The document this memory came from; absent when it came from none. */
  citation?: Citation | null;
}

export interface FactHistory {
  factGroup: string | null;
  selectedRevision: Revision | null;
  selectedValidity: TemporalValidity | null;
  revisions: Revision[];
  segments: TemporalValidity[];
  temporal: { asOf: string | null; knownAsOf: string | null; snapshotSequence: number };
}

export interface ToolCallGroup {
  sessionId: string | null;
  count: number;
  tools: string[];
  firstAt: string | null;
  lastAt: string | null;
}

export interface MemoryListItem {
  kind: 'memory' | 'tool-calls';
  memory?: Memory;
  group?: ToolCallGroup;
}

export interface MemorySearchResponse {
  items: MemoryListItem[];
  nextCursor: string | null;
  typeCounts: Record<string, number>;
  total: number;
}

export interface SessionSummary {
  sessionId: string;
  firstSeenAt: string | null;
  lastSeenAt: string | null;
  memoryCount: number;
  messageCount: number;
  harness: string | null;
}

export interface TopicKeyMatch {
  topicKey: string;
  type: MemoryType;
  memoryId: string;
  content: string;
  updatedAt: string | null;
}

export interface RememberRequest {
  type: string;
  content: string;
  sessionId?: string | null;
  topicKey?: string | null;
  payload?: string | null;
  validFrom?: string | null;
  validTo?: string | null;
  checkConflicts?: boolean;
}

export interface RevisionRequest {
  assertionId: string;
  expectedRevisionId: string;
  content?: string | null;
  validFrom?: string | null;
  validTo?: string | null;
  invalidateAt?: string | null;
  openEnded?: boolean;
}
