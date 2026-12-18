import { profilePath, query, request } from './client';
import { profileUrl } from '../lib/routes';

/** Most files one drop may hold; the daemon refuses more with 413 `too_many_files`. */
export const MAX_DROP_FILES = 100;

/** Largest file the daemon accepts (`pieria.documents.max-file-bytes`). */
export const MAX_FILE_BYTES = 25 * 1024 * 1024;

/**
 * Largest request the daemon accepts (`spring.servlet.multipart.max-request-size`); a bigger one fails
 * as a whole, or the connection is reset before any answer.
 */
export const MAX_DROP_BYTES = 100 * 1024 * 1024;

/** Room for each file's part headers and its `lastModified` part in a request. */
const PART_OVERHEAD_BYTES = 2048;

/**
 * The files of one drop as requests the daemon will take, in order, each a list of indexes into
 * `files`: at most {@link MAX_DROP_FILES} files and {@link MAX_DROP_BYTES} per request. A file over
 * {@link MAX_FILE_BYTES} goes alone, so its refusal names it and fails nothing else.
 */
export function dropBatches(files: File[]): number[][] {
  const batches: number[][] = [];
  let current: number[] = [];
  let bytes = 0;
  const flush = () => {
    if (current.length) batches.push(current);
    current = [];
    bytes = 0;
  };
  files.forEach((file, i) => {
    const cost = file.size + PART_OVERHEAD_BYTES;
    if (file.size > MAX_FILE_BYTES) {
      flush();
      batches.push([i]);
      return;
    }
    if (current.length === MAX_DROP_FILES || bytes + cost > MAX_DROP_BYTES) flush();
    current.push(i);
    bytes += cost;
  });
  flush();
  return batches;
}

/** Where in a document a memory came from; a citation without `part` is document-level. */
export interface Citation {
  documentId: string;
  format: string;
  title: string;
  part?: number | null;
  label?: string | null;
  locator?: Record<string, unknown> | null;
  url?: string | null;
}

export type DocumentStatus = 'queued' | 'reading' | 'ingesting' | 'ready' | 'failed' | string;

export interface DocumentSummary {
  id: string;
  source: string;
  format: string;
  formatName: string;
  title: string;
  fileName: string | null;
  url: string | null;
  trust: string | null;
  status: DocumentStatus;
  error: string | null;
  partCount: number;
  memoryCount: number;
  byteSize: number | null;
  addedAt: string;
  finishedAt: string | null;
  taskId: string | null;
  /** Whether an outside document's memories feed clusters and the wiki. */
  synthesis: boolean;
}

export interface DocumentPart {
  idx: number;
  locator: Record<string, unknown> | null;
  label: string | null;
  text: string;
}

export interface DocumentDetail {
  document: DocumentSummary;
  parts: DocumentPart[];
}

export interface DocumentPage {
  items: DocumentSummary[];
  total: number;
}

export interface DocumentFormat {
  id: string;
  displayName: string;
  extensions: string[];
  inlineViewable: boolean;
}

export interface AddedDocument {
  documentId: string;
  status: 'added' | 'duplicate';
  fileName?: string | null;
  /** ISO instant the document was first added; the earlier drop's for a duplicate. */
  addedAt: string;
}

const documentsPath = (profile: string, suffix = '') => profilePath(profile, `/documents${suffix}`);

export function listDocuments(profile: string, params: { limit?: number; offset?: number }, signal?: AbortSignal): Promise<DocumentPage> {
  return request<DocumentPage>(documentsPath(profile, query({ ...params })), { signal });
}

/** `parts: false` skips the part text: the same shape with `parts` empty, enough to know the document exists. */
export function getDocument(profile: string, id: string, opts?: { parts?: boolean }, signal?: AbortSignal): Promise<DocumentDetail> {
  const suffix = opts?.parts === false ? '?parts=false' : '';
  return request<DocumentDetail>(documentsPath(profile, `/${encodeURIComponent(id)}${suffix}`), { signal });
}

export function documentFormats(signal?: AbortSignal): Promise<DocumentFormat[]> {
  return request<DocumentFormat[]>('/v1/document-formats', { signal });
}

/** One multipart request: a `file` part and a parallel `lastModified` (epoch ms) per file. */
export function addFiles(profile: string, files: File[], own: boolean): Promise<AddedDocument[]> {
  const form = new FormData();
  for (const file of files) {
    form.append('file', file, file.name);
    form.append('lastModified', String(file.lastModified));
  }
  form.append('own', String(own));
  return request<AddedDocument[]>(documentsPath(profile), { method: 'POST', body: form });
}

export function addLink(profile: string, url: string): Promise<AddedDocument[]> {
  return request<AddedDocument[]>(documentsPath(profile, '/link'), { method: 'POST', json: { url } });
}

export function addText(profile: string, text: string, title: string | null | undefined, own: boolean): Promise<AddedDocument[]> {
  return request<AddedDocument[]>(documentsPath(profile, '/text'), { method: 'POST', json: { text, title: title || undefined, own } });
}

export function retryDocument(profile: string, id: string): Promise<DocumentSummary> {
  return request<DocumentSummary>(documentsPath(profile, `/${encodeURIComponent(id)}/retry`), { method: 'POST' });
}

export function updateDocument(profile: string, id: string, body: { synthesis: boolean }): Promise<DocumentSummary> {
  return request<DocumentSummary>(documentsPath(profile, `/${encodeURIComponent(id)}`), { method: 'PATCH', json: body });
}

export function forgetDocument(profile: string, id: string): Promise<null> {
  return request<null>(documentsPath(profile, `/${encodeURIComponent(id)}`), { method: 'DELETE' });
}

/** For an `<a href>`: the stored original, opened inline when the format is browser-safe. */
export function originalUrl(profile: string, id: string): string {
  return documentsPath(profile, `/${encodeURIComponent(id)}/original`);
}

/** The console page for a document, optionally scrolled to one part. */
export function documentUrl(profile: string, id: string, part?: number | null): string {
  const base = profileUrl(profile, `documents/${encodeURIComponent(id)}`);
  return part === undefined || part === null ? base : `${base}?part=${part}`;
}
