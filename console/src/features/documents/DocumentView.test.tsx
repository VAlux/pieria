import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import { DocumentView } from './DocumentView';
import type { DocumentDetail } from '../../api/documents';
import { mockApi, renderAt, reply } from '../../test/render';

const scroll = vi.fn();
beforeEach(() => { Element.prototype.scrollIntoView = scroll; scroll.mockClear(); });
afterEach(() => vi.restoreAllMocks());

const detail: DocumentDetail = {
  document: {
    id: 'd1', source: 'file', format: 'pdf', formatName: 'PDF', title: 'Q3 report.pdf', fileName: 'Q3 report.pdf', url: null, trust: 'outside',
    status: 'ready', error: null, partCount: 3, memoryCount: 1, byteSize: 1000, addedAt: '2026-12-02T10:00:00Z', finishedAt: null, taskId: null, synthesis: false
  },
  parts: [
    { idx: 0, locator: { page: 1 }, label: 'page 1', text: 'Intro text' },
    { idx: 1, locator: { page: 2 }, label: 'page 2', text: 'Budget text' },
    { idx: 2, locator: { page: 3 }, label: 'page 3', text: 'Outlook text' }
  ]
};
const memories = {
  items: [{ kind: 'memory', memory: { id: 'm1', type: 'fact', content: 'Budget is 5M', topicKey: null, sessionId: 'doc:d1', superseded: false, payload: null, createdAt: null } }],
  nextCursor: null, typeCounts: { fact: 1 }, total: 1
};

function view(url: string, extra: Record<string, unknown> = {}) {
  const calls = mockApi({ '/v1/profiles/p/documents/d1': detail, '/v1/profiles/p/memories/search': memories, ...extra });
  renderAt('/p/:profile/documents/:documentId', url, <DocumentView />);
  return calls;
}

describe('DocumentView', () => {
  it('viewHighlightsThePartFromQuery', async () => {
    view('/p/p/documents/d1?part=1');
    const heading = await screen.findByRole('heading', { name: 'page 2' });
    const section = heading.closest('section')!;
    expect(section.className).toMatch(/highlight/);
    expect(scroll).toHaveBeenCalled();
    expect(screen.getByRole('heading', { name: 'page 1' }).closest('section')!.className).not.toMatch(/highlight/);
  });

  it('viewToleratesAnOutOfRangePart', async () => {
    view('/p/p/documents/d1?part=99');
    await screen.findByRole('heading', { name: 'page 1' });
    expect(scroll).not.toHaveBeenCalled();
    expect(document.querySelector('[class*="highlight"]')).toBeNull();
  });

  it('viewListsMemoriesFromTheDocumentSession', async () => {
    const calls = view('/p/p/documents/d1');
    expect(await screen.findByText('Budget is 5M')).toBeInTheDocument();
    const search = calls.find(c => c.url.pathname === '/v1/profiles/p/memories/search')!;
    expect(search.url.searchParams.get('session')).toBe('doc:d1');
    expect(screen.getByRole('link', { name: 'Open original' })).toHaveAttribute('href', '/v1/profiles/p/documents/d1/original');
    expect(screen.getByRole('link', { name: 'Open original' })).toHaveAttribute('rel', 'noopener noreferrer');
    expect(screen.getByRole('link', { name: 'Download' })).toHaveAttribute('download');
  });

  it('viewShowsRemovedWhenTheDocumentIsGone', async () => {
    view('/p/p/documents/d1', { '/v1/profiles/p/documents/d1': reply(404, { error: 'not_found', message: 'no such document' }) });
    expect(await screen.findByText(/no longer exists|removed/i)).toBeInTheDocument();
  });
});
