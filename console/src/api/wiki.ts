import type { ConflictNotice } from './conflicts';
import { profilePath, query, request } from './client';
import type { GeneratedBy, SlotRole } from './models';
import type { MemoryOrigin, TemporalValidity } from './types';

export type WikiArticleState = 'current' | 'stale' | 'absent' | 'writing';

/** One page, Home, or a glossary entry; Home has id `home`. */
export interface WikiCard {
  id: string;
  title: string;
  kind: 'entity' | 'cluster' | 'code' | 'home' | string;
  support: number;
  article: WikiArticleState;
  generatedBy: GeneratedBy | null;
}

/** An outline section; sections nest at most two deep. */
export interface WikiSection {
  title: string;
  pages: WikiCard[];
  sections: WikiSection[];
}

export interface WikiOverview {
  enabled: boolean;
  home: WikiCard;
  sections: WikiSection[];
  outlineSource: 'model' | 'fallback' | null;
}

export interface WikiStatus {
  enabled: boolean;
  resolvedAt: string | null;
  subjects: number;
  pages: number;
  glossary: number;
  current: number;
  stale: number;
  absent: number;
  outlineSource: string | null;
  /** Subject ids a write task is running for. */
  writing: string[];
}

export interface WikiCitation {
  ref: string;
  memoryId: string;
  excerpt: string;
  type: string;
  origin: 'direct' | 'recall' | 'past' | string;
  validity: TemporalValidity[];
  /** The outside source the memory came from; absent for the person's own. */
  source?: MemoryOrigin | null;
}

export interface WikiPage {
  card: WikiCard;
  /** Only a `page` can be written; Home is a page. */
  state: 'page' | 'glossary' | 'hidden';
  aliases: string[];
  /** Null for a glossary or hidden subject and for a page not yet written. */
  body: string | null;
  writtenAt: string | null;
  citations: WikiCitation[];
  /** The page a glossary entry belongs to. */
  parent: WikiCard | null;
  glossary: WikiCard[];
  related: WikiCard[];
  /** Outside sources the article draws on; empty when it uses none. */
  outsideSources: MemoryOrigin[];
  /** Open conflicts now on the memories the article was written from; absent when there are none. */
  conflicts?: ConflictNotice[];
}

export interface WikiTaskStarted {
  taskId: string;
  alreadyRunning: boolean;
}

export function wikiOverview(profile: string, signal?: AbortSignal): Promise<WikiOverview> {
  return request<WikiOverview>(profilePath(profile, '/wiki'), { signal });
}

export function wikiStatus(profile: string, signal?: AbortSignal): Promise<WikiStatus> {
  return request<WikiStatus>(profilePath(profile, '/wiki/status'), { signal });
}

export function wikiPage(profile: string, id: string, signal?: AbortSignal): Promise<WikiPage> {
  return request<WikiPage>(profilePath(profile, `/wiki/pages/${encodeURIComponent(id)}`), { signal });
}

/**
 * Starts a write task for one page; `use` writes it with that member of the big slot (409 `no_fallback` when there is none).
 * A glossary or hidden subject is 409 `not_a_page`, and Home before any outline is 409 `no_outline`.
 */
export function writeWikiPage(profile: string, id: string, use?: SlotRole): Promise<WikiTaskStarted> {
  return request<WikiTaskStarted>(profilePath(profile, `/wiki/pages/${encodeURIComponent(id)}/write`),
    { method: 'POST', json: use ? { use } : {} });
}

/**
 * Starts a build; `articles` caps how many articles it writes (0 resolves the outline only), and `force` regenerates
 * the outline with the model even when the pages have not drifted.
 */
export function buildWiki(profile: string, articles?: number, force?: boolean): Promise<WikiTaskStarted> {
  return request<WikiTaskStarted>(profilePath(profile, `/wiki/build${query({ articles, force })}`), { method: 'POST', json: {} });
}

export function searchWiki(profile: string, q: string, limit = 12, signal?: AbortSignal): Promise<WikiCard[]> {
  return request<WikiCard[]>(profilePath(profile, `/wiki/search${query({ q, limit })}`), { signal });
}

/** One subject's curation: what the model decided, or that it is still waiting. */
export interface WikiCurationEntry {
  id: string;
  /** The title the wiki shows: the decided one once a decision renamed the subject. */
  title: string;
  /** The subject's raw resolved name, before curation. */
  name: string;
  prior: number;
  support: number;
  places: number;
  share: number;
  action: 'topic' | 'merge' | 'child' | 'drop' | null;
  decidedTitle: string | null;
  intoId: string | null;
  intoTitle: string | null;
  reason: string | null;
  decidedAt: string | null;
  /** True while the subject is due a new decision: none yet, or one that is too old or points at a non-candidate. */
  waiting: boolean;
  /** What the subject became after the page budget and every merge and child chain. */
  state: 'page' | 'glossary' | 'hidden';
  parentId: string | null;
  parentTitle: string | null;
}

/** Why the wiki's topics are what they are, by prior; no entries while the wiki is off. */
export function wikiCuration(profile: string, signal?: AbortSignal): Promise<{ entries: WikiCurationEntry[] }> {
  return request<{ entries: WikiCurationEntry[] }>(profilePath(profile, '/wiki/curation'), { signal });
}
