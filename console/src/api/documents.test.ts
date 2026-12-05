import { afterEach, describe, expect, it, vi } from 'vitest';
import { addFiles, getDocument, addLink, addText, documentUrl, originalUrl } from './documents';
import { mockApi } from '../test/render';

afterEach(() => vi.restoreAllMocks());

describe('documents api', () => {
  it('addFilesSendsMultipartWithLastModified', async () => {
    const calls = mockApi({ '/v1/profiles/my%20p/documents': [{ documentId: 'd1', status: 'added', fileName: 'a.txt' }] });
    const a = new File(['one'], 'a.txt', { lastModified: 1700000000000 });
    const b = new File(['two'], 'b.md', { lastModified: 1700000005000 });

    const added = await addFiles('my p', [a, b], true);

    expect(added[0].documentId).toBe('d1');
    expect(calls[0].init?.method).toBe('POST');
    const form = calls[0].init?.body as FormData;
    expect(form.getAll('file').map(f => (f as File).name)).toEqual(['a.txt', 'b.md']);
    expect(form.getAll('lastModified')).toEqual(['1700000000000', '1700000005000']);
    expect(form.get('own')).toBe('true');
    expect(new Headers(calls[0].init?.headers).has('Content-Type')).toBe(false);
  });

  it('addsALinkAndATextAsJson', async () => {
    const calls = mockApi({ '/v1/profiles/p/documents/link': [], '/v1/profiles/p/documents/text': [] });
    await addLink('p', 'https://example.com/a');
    await addText('p', 'hello', 'Note', false);
    expect(calls[0].init?.body).toBe('{"url":"https://example.com/a"}');
    expect(calls[1].init?.body).toBe('{"text":"hello","title":"Note","own":false}');
  });

  it('getDocumentAsksForNoPartsOnlyWhenToldTo', async () => {
    const calls = mockApi({ '/v1/profiles/p/documents/d1': { document: { id: 'd1' }, parts: [] } });
    await getDocument('p', 'd1');
    await getDocument('p', 'd1', { parts: false });
    expect(calls.map(c => c.url.search)).toEqual(['', '?parts=false']);
  });

  it('buildsLinks', () => {
    expect(originalUrl('my p', 'd 1')).toBe('/v1/profiles/my%20p/documents/d%201/original');
    expect(documentUrl('my p', 'd1')).toBe('/p/my%20p/documents/d1');
    expect(documentUrl('p', 'd1', 0)).toBe('/p/p/documents/d1?part=0');
  });
});
