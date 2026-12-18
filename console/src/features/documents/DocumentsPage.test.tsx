import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { DocumentsPage } from './DocumentsPage';
import type { DocumentSummary } from '../../api/documents';
import { mockApi, renderAt, reply, testClient } from '../../test/render';
import { qk } from '../../api/queries';

afterEach(() => vi.restoreAllMocks());

function doc(over: Partial<DocumentSummary>): DocumentSummary {
  return {
    id: 'd1', source: 'file', format: 'pdf', formatName: 'PDF', title: 'Q3 report.pdf', fileName: 'Q3 report.pdf', url: null, trust: 'outside',
    status: 'ready', error: null, partCount: 4, memoryCount: 12, byteSize: 1000, addedAt: '2026-12-02T10:00:00Z', finishedAt: '2026-12-02T10:01:00Z', taskId: null, synthesis: false, ...over
  };
}

function page(items: DocumentSummary[]) {
  return { items, total: items.length };
}

function show(routes: Record<string, unknown>, client = testClient()) {
  const calls = mockApi({ '/v1/tasks': { tasks: [] }, ...routes });
  renderAt('/p/:profile/documents', '/p/p/documents', <DocumentsPage />, client);
  return { calls, client };
}

describe('DocumentsPage', () => {
  it('listShowsStatusAndMemoryCount', async () => {
    show({ '/v1/profiles/p/documents': page([doc({}), doc({ id: 'd2', title: 'Notes', format: 'md', trust: 'own', status: 'queued', memoryCount: 0 })]) });
    const ready = (await screen.findByRole('link', { name: 'Q3 report.pdf' })).closest('li')!;
    expect(within(ready).getByText('12 memories')).toBeInTheDocument();
    expect(within(ready).getByText('outside')).toBeInTheDocument();
    expect(within(ready).getByRole('link', { name: 'Open original' })).toHaveAttribute('href', '/v1/profiles/p/documents/d1/original');
    expect(within(ready).getByRole('link', { name: 'Open original' })).toHaveAttribute('target', '_blank');
    const queued = screen.getByRole('link', { name: 'Notes' }).closest('li')!;
    expect(within(queued).getByText('queued')).toBeInTheDocument();
    expect(within(queued).getByText('own notes')).toBeInTheDocument();
  });

  it('shows the toggle only on outside documents', async () => {
    const { calls } = show({
      '/v1/profiles/p/documents': page([doc({}), doc({ id: 'd2', title: 'Notes', trust: 'own' })]),
      '/v1/profiles/p/documents/d1': (_u: URL, init?: RequestInit) => ({ ...doc({}), synthesis: JSON.parse(String(init?.body)).synthesis })
    });
    const outside = (await screen.findByRole('link', { name: 'Q3 report.pdf' })).closest('li')!;
    const own = screen.getByRole('link', { name: 'Notes' }).closest('li')!;
    expect(within(own).queryByRole('switch')).toBeNull();
    const toggle = within(outside).getByRole('switch', { name: 'Use in clusters and wiki' });
    expect(within(outside).getByText('Its content joins topics and wiki articles, always labelled with this source. Clustering it uses model calls during sleep.')).toBeInTheDocument();

    await userEvent.click(toggle);

    await waitFor(() => expect(calls.some(c => c.init?.method === 'PATCH')).toBe(true));
    expect(JSON.parse(String(calls.find(c => c.init?.method === 'PATCH')?.init?.body))).toEqual({ synthesis: true });
  });

  it('failedRowOffersRetry', async () => {
    const { calls, client } = show({
      '/v1/profiles/p/documents': page([doc({ status: 'failed', error: 'the model wasn\'t available — retry once it\'s running', memoryCount: 0 })]),
      '/v1/profiles/p/documents/d1/retry': doc({ status: 'queued' })
    });
    const invalidate = vi.spyOn(client, 'invalidateQueries');
    expect(await screen.findByText('the model wasn\'t available — retry once it\'s running')).toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await waitFor(() => expect(calls.some(c => c.url.pathname.endsWith('/d1/retry') && c.init?.method === 'POST')).toBe(true));
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({ queryKey: qk.document('p', 'd1') }));
    expect(invalidate).toHaveBeenCalledWith({ queryKey: qk.documentSummary('p', 'd1') });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: qk.documents('p') });
  });

  it('forgetConfirmsWithMemoryCount', async () => {
    const { calls, client } = show({
      '/v1/profiles/p/documents': page([doc({})]),
      '/v1/profiles/p/documents/d1': (_u: URL, init?: RequestInit) => init?.method === 'DELETE' ? null : {}
    });
    const invalidate = vi.spyOn(client, 'invalidateQueries');
    await userEvent.click(await screen.findByRole('button', { name: 'Forget' }));
    expect(screen.getByText('Forget Q3 report.pdf? Its 12 memories go with it.')).toBeInTheDocument();
    expect(calls.some(c => c.init?.method === 'DELETE')).toBe(false);
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Forget' }));
    await waitFor(() => expect(calls.some(c => c.init?.method === 'DELETE')).toBe(true));
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({ queryKey: qk.documentSummary('p', 'd1') }));
    expect(invalidate).toHaveBeenCalledWith({ queryKey: qk.documents('p') });
  });

  it('forgetConflictShowsTheServerMessageAndKeepsTheRow', async () => {
    show({
      '/v1/profiles/p/documents': page([doc({})]),
      '/v1/profiles/p/documents/d1': (_u: URL, init?: RequestInit) =>
        init?.method === 'DELETE' ? reply(409, { error: 'conflict', message: 'still being read; try again shortly' }) : {}
    });
    await userEvent.click(await screen.findByRole('button', { name: 'Forget' }));
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Forget' }));
    expect(await screen.findByText('still being read; try again shortly')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Q3 report.pdf' })).toBeInTheDocument();
  });

  it('unknownFormatGetsGenericIcon', async () => {
    show({ '/v1/profiles/p/documents': page([doc({}), doc({ id: 'd2', title: 'Odd', format: 'quantum' })]) });
    const known = (await screen.findByRole('link', { name: 'Q3 report.pdf' })).closest('li')!;
    const odd = screen.getByRole('link', { name: 'Odd' }).closest('li')!;
    expect(known.querySelector('[data-format-icon]')?.getAttribute('data-format-icon')).toBe('document');
    expect(odd.querySelector('[data-format-icon]')?.getAttribute('data-format-icon')).toBe('file');
  });

  it('showsTaskProgressWhileIngesting', async () => {
    show({
      '/v1/profiles/p/documents': page([doc({ status: 'ingesting', taskId: 't1', memoryCount: 0 })]),
      '/v1/tasks': { tasks: [{ id: 't1', kind: 'document', profile: 'p', status: 'RUNNING', startedAtEpochMs: 0, errorKind: null, errorMessage: null,
        lanes: [{ name: 'Extract', state: 'RUNNING', phase: null, done: 2, total: 4, phaseStartedAtEpochMs: 0 }] }] }
    });
    expect(await screen.findByText('2 / 4 · 50%')).toBeInTheDocument();
  });

  function many(from: number, count: number) {
    return Array.from({ length: count }, (_, i) => doc({ id: `d${from + i}`, title: `Doc ${from + i}` }));
  }

  it('pagerMovesBetweenPagesAndShowsTheRange', async () => {
    show({
      '/v1/profiles/p/documents': (url: URL) => {
        const offset = Number(url.searchParams.get('offset'));
        return { items: offset === 0 ? many(0, 50) : many(50, 5), total: 55 };
      }
    });
    expect(await screen.findByText('1–50 of 55')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Previous' })).toBeDisabled();
    await userEvent.click(screen.getByRole('button', { name: 'Next' }));
    expect(await screen.findByText('51–55 of 55')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Next' })).toBeDisabled();
    await userEvent.click(screen.getByRole('button', { name: 'Previous' }));
    expect(await screen.findByText('1–50 of 55')).toBeInTheDocument();
  });

  it('forgettingTheOnlyRowOnALaterPageMovesBackToTheLastPage', async () => {
    let forgotten = false;
    show({
      '/v1/profiles/p/documents': (url: URL) => {
        const offset = Number(url.searchParams.get('offset'));
        if (forgotten) return { items: offset === 0 ? many(0, 50) : [], total: 50 };
        return { items: offset === 0 ? many(0, 50) : many(50, 1), total: 51 };
      },
      '/v1/profiles/p/documents/d50': (_u: URL, init?: RequestInit) => { if (init?.method === 'DELETE') forgotten = true; return null; }
    });
    await userEvent.click(await screen.findByRole('button', { name: 'Next' }));
    await userEvent.click(await screen.findByRole('button', { name: 'Forget' }));
    await userEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Forget' }));
    expect(await screen.findByRole('link', { name: 'Doc 0' })).toBeInTheDocument();
  });
});
