import { keepPreviousData, QueryClient, useQuery } from '@tanstack/react-query';
import { ApiError } from './client';
import { documentFormats } from './documents';
import { getMemory, listSessions, memoryHistory, searchMemories, type MemorySearchParams } from './memories';
import { getSlots } from './models';
import { daemonHealth, daemonStatus, listProfiles, profileStats } from './profiles';

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 15_000,
      refetchOnWindowFocus: true,
      retry: (count, error) => !(error instanceof ApiError && error.status < 500) && count < 2
    }
  }
});

/** Query keys: everything profile-scoped starts with ['profile', name] so a switch invalidates cleanly. */
export const qk = {
  profiles: ['profiles'] as const,
  status: ['status'] as const,
  health: ['health'] as const,
  profile: (p: string) => ['profile', p] as const,
  stats: (p: string) => ['profile', p, 'stats'] as const,
  memories: (p: string, params: unknown) => ['profile', p, 'memories', params] as const,
  memory: (p: string, id: string) => ['profile', p, 'memory', id] as const,
  history: (p: string, id: string, at: unknown) => ['profile', p, 'memory', id, 'history', at] as const,
  sessions: (p: string) => ['profile', p, 'sessions'] as const,
  topicKeys: (p: string, q: string, type?: string) => ['profile', p, 'topic-keys', q, type] as const,
  audit: (scope: string | null, params: unknown) => ['audit', scope, params] as const,
  auditFacets: (scope: string | null, params: unknown) => ['audit', scope, 'facets', params] as const,
  auditEvent: (id: string) => ['audit', 'event', id] as const,
  tasks: (profile?: string | null) => ['tasks', profile ?? null] as const,
  configSchema: ['config', 'schema'] as const,
  globalConfig: ['config', 'global'] as const,
  profileConfig: (p: string) => ['profile', p, 'config'] as const,
  sleep: (p: string) => ['profile', p, 'sleep'] as const,
  now: (p: string, asOf?: string | null) => ['profile', p, 'now', asOf ?? null] as const,
  assessment: (p: string) => ['profile', p, 'assessment'] as const,
  conflicts: (p: string, params: unknown) => ['profile', p, 'conflicts', params] as const,
  conflict: (p: string, id: string, at: unknown) => ['profile', p, 'conflict', id, at] as const,
  freshness: (p: string, cursor?: string) => ['profile', p, 'freshness', cursor ?? null] as const,
  dependencies: (p: string, id: string, at: unknown) => ['profile', p, 'memory', id, 'dependencies', at] as const,
  folders: (p: string, id: string, at: unknown) => ['profile', p, 'memory', id, 'folders', at] as const,
  repositories: (p: string) => ['profile', p, 'repositories'] as const,
  dependencyTargets: (p: string, params: unknown) => ['profile', p, 'dependency-targets', params] as const,
  dependencySuggestions: (p: string) => ['profile', p, 'dependency-suggestions'] as const,
  wikiStatus: (p: string) => ['profile', p, 'wiki', 'status'] as const,
  wikiOverview: (p: string) => ['profile', p, 'wiki', 'overview'] as const,
  wikiPage: (p: string, id: string) => ['profile', p, 'wiki', 'page', id] as const,
  wikiCuration: (p: string) => ['profile', p, 'wiki', 'curation'] as const,
  wikiSearch: (p: string, q: string) => ['profile', p, 'wiki', 'search', q] as const,
  graph: (p: string, ...rest: unknown[]) => ['profile', p, 'graph', ...rest] as const,
  clusters: (p: string, ...rest: unknown[]) => ['profile', p, 'clusters', ...rest] as const,
  documents: (p: string) => ['documents', p] as const,
  document: (p: string, id: string) => ['document', p, id] as const,
  documentSummary: (p: string, id: string) => ['documentSummary', p, id] as const,
  documentFormats: ['documentFormats'] as const,
  harvesters: ['harvesters'] as const,
  modelProviders: ['models', 'providers'] as const,
  providerModels: (id: string) => ['models', 'providers', id, 'models'] as const,
  modelSlots: ['models', 'slots'] as const,
  sources: (p: string) => ['profile', p, 'sources'] as const,
  source: (p: string, id: string) => ['profile', p, 'sources', id] as const,
  sourceRuns: (p: string, id: string) => ['profile', p, 'sources', id, 'runs'] as const,
  sourceChanges: (p: string, what: unknown) => ['profile', p, 'source-changes', what] as const,
  usage: (p: string, days: number) => ['profile', p, 'usage', days] as const
};

export function useProfiles() {
  return useQuery({ queryKey: qk.profiles, queryFn: ({ signal }) => listProfiles(signal), staleTime: 30_000 });
}

export function useStatus() {
  return useQuery({ queryKey: qk.status, queryFn: ({ signal }) => daemonStatus(signal), refetchInterval: 30_000, retry: false });
}

export function useHealth() {
  return useQuery({ queryKey: qk.health, queryFn: ({ signal }) => daemonHealth(signal), refetchInterval: 30_000, retry: false });
}

export function useStats(profile: string) {
  return useQuery({ queryKey: qk.stats(profile), queryFn: ({ signal }) => profileStats(profile, signal), enabled: Boolean(profile) });
}

export function useMemorySearch(profile: string, params: MemorySearchParams) {
  return useQuery({
    queryKey: qk.memories(profile, params),
    queryFn: ({ signal }) => searchMemories(profile, params, signal),
    placeholderData: keepPreviousData,
    enabled: Boolean(profile)
  });
}

export function useMemory(profile: string, id: string | null | undefined) {
  return useQuery({
    queryKey: qk.memory(profile, id ?? ''),
    queryFn: ({ signal }) => getMemory(profile, id!, signal),
    enabled: Boolean(profile && id)
  });
}

export function useMemoryHistory(profile: string, id: string | null | undefined, at: { asOf?: string | null; knownAsOf?: string | null }) {
  return useQuery({
    queryKey: qk.history(profile, id ?? '', at),
    queryFn: ({ signal }) => memoryHistory(profile, id!, at, signal),
    enabled: Boolean(profile && id),
    retry: false
  });
}

export function useSessions(profile: string) {
  return useQuery({ queryKey: qk.sessions(profile), queryFn: ({ signal }) => listSessions(profile, undefined, signal), enabled: Boolean(profile), staleTime: 60_000 });
}

/** The three model slots; the wiki and cluster views read it to name the primary and fallback. */
export function useModelSlots() {
  return useQuery({ queryKey: qk.modelSlots, queryFn: ({ signal }) => getSlots(signal), staleTime: 30_000, retry: false });
}

/** The installed document formats; fetched only when `enabled` (a page that shows a citation). */
export function useDocumentFormats(enabled = true) {
  return useQuery({ queryKey: qk.documentFormats, queryFn: ({ signal }) => documentFormats(signal), enabled, staleTime: 300_000, retry: false });
}
