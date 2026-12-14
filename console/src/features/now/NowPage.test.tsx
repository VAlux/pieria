import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { NowPage } from './NowPage';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const item = (id: string, content: string, extra: object = {}) => ({
  memoryId: id, content, type: 'fact', profile: 'p', sourceLabel: null, importance: 'high', importanceSetBy: 'model',
  anchor: null, urgency: null, urgent: false, days: null, reason: null, pinned: false, dismissed: false,
  statedAt: '2026-09-30T10:00:00Z', ...extra
});

const TITLES = ['Important and urgent', 'Important, not urgent', 'Urgent, not important', 'Neither'];

function response(groups: { items?: unknown[]; count?: number; nextCursor?: string | null }[] = [], extra: object = {}) {
  return {
    asOf: '2026-10-01T12:00:00Z', multiSpace: false, waiting: 0, failed: 0,
    groups: TITLES.map((title, i) => {
      const g = groups[i] ?? {};
      const items = g.items ?? [];
      return { group: i + 1, title, count: g.count ?? items.length, items, nextCursor: g.nextCursor ?? null };
    }),
    ...extra
  };
}

function show(routes: Record<string, unknown>) {
  const calls = mockApi(routes);
  renderAt('/p/:profile', '/p/p', <NowPage />);
  return calls;
}

describe('NowPage', () => {
  it('rendersTheGroupsInOrder', async () => {
    show({ '/v1/profiles/p/now': response([{ items: [item('a', 'Submit tax return')] }]) });

    const headings = await screen.findAllByRole('heading', { level: 2 });
    expect(headings.map(h => TITLES.find(t => h.textContent?.includes(t)))).toEqual(TITLES);
    expect(screen.getByText('Submit tax return')).toBeInTheDocument();
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('Now · p');
  });

  it('showsHowManyAreWaitingForAssessment', async () => {
    show({ '/v1/profiles/p/now': response([], { waiting: 312 }) });
    expect(await screen.findByText('312 waiting for assessment')).toBeInTheDocument();
  });

  it('hidesTheWaitingNoteWhenNothingWaits', async () => {
    show({ '/v1/profiles/p/now': response() });
    await screen.findByText('Neither', { exact: false });
    expect(screen.queryByText(/waiting for assessment/)).toBeNull();
  });

  it('collapsesNeitherAndShowsItsCount', async () => {
    show({ '/v1/profiles/p/now': response([{}, {}, {}, { items: [item('z', 'Water the plants')], count: 6912 }]) });

    const neither = await screen.findByRole('button', { name: /Neither/ });
    expect(neither).toHaveTextContent('6,912');
    expect(neither).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByText('Water the plants')).toBeNull();

    await userEvent.click(neither);
    expect(screen.getByText('Water the plants')).toBeInTheDocument();
  });

  it('opensTheUrgentNotImportantGroupOnlyWhenItHasItems', async () => {
    show({ '/v1/profiles/p/now': response([{}, {}, { items: [item('w', 'Webinar starts')] }]) });
    expect(await screen.findByRole('button', { name: /Urgent, not important/ })).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('button', { name: /Important, not urgent/ })).toHaveAttribute('aria-expanded', 'true');
  });

  it('showsUrgencySourceReasonAndPinOnARow', async () => {
    show({
      '/v1/profiles/p/now': response([{
        items: [item('a', 'Pay kindergarten fee', { urgency: 'due today', sourceLabel: 'Notes', reason: 'legal deadline', pinned: true })]
      }])
    });
    expect(await screen.findByText('due today')).toBeInTheDocument();
    expect(screen.getByText('Notes')).toBeInTheDocument();
    expect(screen.getByText('why: legal deadline')).toBeInTheDocument();
    expect(screen.getByText('pinned')).toBeInTheDocument();
  });

  it('namesTheModelThatJudgedARow', async () => {
    show({
      '/v1/profiles/p/now': response([{
        items: [item('a', 'Pay kindergarten fee', {
          reason: 'legal deadline',
          generatedBy: { slot: 'small', role: 'fallback', provider: 'remote', model: 'gpt-x' }
        })]
      }])
    });
    expect(await screen.findByText('why: legal deadline')).toBeInTheDocument();
    expect(screen.getByText('· judged by remote · gpt-x (fallback)')).toBeInTheDocument();
  });

  it('aCorrectionUpdatesTheRow', async () => {
    let pinned = false;
    const calls = show({
      '/v1/profiles/p/now': () => response([{ items: [item('a', 'Sign the lease', { pinned })] }]),
      '/v1/profiles/p/memories/a/attention': () => { pinned = true; return item('a', 'Sign the lease', { pinned: true }); }
    });
    await userEvent.click(await screen.findByRole('button', { name: /Sign the lease/ }));
    expect(screen.queryByText('pinned')).toBeNull();
    expect(screen.getByRole('link', { name: /Open memory/ })).toHaveAttribute('href', '/p/p/memories/a');

    await userEvent.click(screen.getByRole('button', { name: 'Pin' }));

    expect(await screen.findByText('pinned')).toBeInTheDocument();
    const put = calls.find(c => c.init?.method === 'PUT');
    expect(put?.url.pathname).toBe('/v1/profiles/p/memories/a/attention');
    expect(put?.init?.body).toBe('{"pinned":true}');
    // The list is read again so groups reflect the correction.
    await waitFor(() => expect(calls.filter(c => c.url.pathname === '/v1/profiles/p/now').length).toBeGreaterThan(1));
  });

  it('clearsTheImportanceOverrideWithNull', async () => {
    const calls = show({
      '/v1/profiles/p/now': response([{ items: [item('a', 'Sign the lease', { importanceSetBy: 'person' })] }]),
      '/v1/profiles/p/memories/a/attention': item('a', 'Sign the lease')
    });
    await userEvent.click(await screen.findByRole('button', { name: /Sign the lease/ }));
    const importance = screen.getByRole('group', { name: 'Importance' });
    expect(within(importance).getByRole('button', { name: 'High' })).toHaveAttribute('aria-pressed', 'true');

    await userEvent.click(within(importance).getByRole('button', { name: "Model's" }));

    await waitFor(() => expect(calls.find(c => c.init?.method === 'PUT')?.init?.body).toBe('{"importance":null}'));
  });

  it('setsADeadlineDateAndClearsItBackToTheModelsDate', async () => {
    const calls = show({
      '/v1/profiles/p/now': response([{ items: [item('a', 'Sign the lease')] }]),
      '/v1/profiles/p/memories/a/attention': item('a', 'Sign the lease')
    });
    await userEvent.click(await screen.findByRole('button', { name: /Sign the lease/ }));
    fireEvent.change(screen.getByLabelText('Date'), { target: { value: '2026-12-10' } });
    await userEvent.click(screen.getByRole('button', { name: 'Save date' }));
    await waitFor(() => expect(calls.filter(c => c.init?.method === 'PUT')).toHaveLength(1));
    expect(calls.find(c => c.init?.method === 'PUT')?.init?.body).toBe('{"anchor":{"kind":"deadline","value":"2026-12-10"}}');

    await userEvent.click(screen.getByRole('button', { name: "Use model's date" }));
    await waitFor(() => expect(calls.filter(c => c.init?.method === 'PUT')).toHaveLength(2));
    expect(calls.filter(c => c.init?.method === 'PUT')[1].init?.body).toBe('{"anchor":null}');

    fireEvent.change(screen.getByLabelText('Kind'), { target: { value: 'none' } });
    await userEvent.click(screen.getByRole('button', { name: 'Save date' }));
    await waitFor(() => expect(calls.filter(c => c.init?.method === 'PUT')).toHaveLength(3));
    expect(calls.filter(c => c.init?.method === 'PUT')[2].init?.body).toBe('{"anchor":{"kind":"none"}}');
  });

  it('dismissesAnItem', async () => {
    const calls = show({
      '/v1/profiles/p/now': response([{ items: [item('a', 'Sign the lease')] }]),
      '/v1/profiles/p/memories/a/attention': item('a', 'Sign the lease', { dismissed: true })
    });
    await userEvent.click(await screen.findByRole('button', { name: /Sign the lease/ }));
    await userEvent.click(screen.getByRole('button', { name: 'Dismiss' }));
    await waitFor(() => expect(calls.find(c => c.init?.method === 'PUT')?.init?.body).toBe('{"dismissed":true}'));
  });

  it('changingAsOfRefetches', async () => {
    const calls = show({ '/v1/profiles/p/now': response([{ items: [item('a', 'Sign the lease')] }]) });
    await screen.findByText('Sign the lease');
    expect(calls[0].url.searchParams.has('asOf')).toBe(false);

    fireEvent.change(screen.getByLabelText('As of'), { target: { value: '2026-10-01' } });

    await waitFor(() => expect(calls.some(c => c.url.searchParams.has('asOf'))).toBe(true));
    const asOf = calls.find(c => c.url.searchParams.has('asOf'))!.url.searchParams.get('asOf')!;
    expect(asOf).toMatch(/^2026-10-01T23:59:59(?:[+-]\d{2}:\d{2})$/);
  });

  it('ownerChipsOnlyForSeveralSpaces', async () => {
    const one = response([{ items: [item('a', 'Sign the lease', { profile: 'Family' })] }], { multiSpace: false });
    mockApi({ '/v1/profiles/p/now': one });
    const first = renderAt('/p/:profile', '/p/p', <NowPage />);
    await screen.findByText('Sign the lease');
    expect(screen.queryByText('Family')).toBeNull();
    first.unmount();
    vi.restoreAllMocks();

    mockApi({ '/v1/profiles/p/now': { ...one, multiSpace: true } });
    renderAt('/p/:profile', '/p/p', <NowPage />);
    expect(await screen.findByText('Family')).toBeInTheDocument();
  });

  it('showMoreAppendsTheNextPageOfThatGroup', async () => {
    const calls = show({
      '/v1/profiles/p/now': (url: URL) => (url.searchParams.get('cursor')
        ? response([{ items: [item('b', 'Second page item')] }, {}, {}, {}].map((g, i) => (i === 0 ? { ...g, count: 2 } : g)))
        : response([{ items: [item('a', 'First page item')], count: 2, nextCursor: 'c1' }]))
    });
    await userEvent.click(await screen.findByRole('button', { name: 'Show more' }));

    expect(await screen.findByText('Second page item')).toBeInTheDocument();
    expect(screen.getByText('First page item')).toBeInTheDocument();
    const page = calls.find(c => c.url.searchParams.get('cursor') === 'c1')!;
    expect(page.url.searchParams.get('group')).toBe('1');
    expect(screen.queryByRole('button', { name: 'Show more' })).toBeNull();
  });

  it('aRefetchAfterACorrectionDropsAppendedPagesSoNoRowRepeats', async () => {
    const errors = vi.spyOn(console, 'error').mockImplementation(() => undefined);
    const ids = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, i) => item(`m${from + i}`, `Item ${from + i}`));
    let dismissed = false;
    const calls = show({
      '/v1/profiles/p/now': (url: URL) => {
        if (url.searchParams.get('cursor')) return response([{ items: ids(3, 4), count: 4 }]);
        // After dismissing m1 the first page shifts up and now includes m3, which the old second page also holds.
        return dismissed
          ? response([{ items: ids(2, 3), count: 3, nextCursor: 'c2' }])
          : response([{ items: ids(1, 2), count: 4, nextCursor: 'c1' }]);
      },
      '/v1/profiles/p/memories/m1/attention': () => { dismissed = true; return item('m1', 'Item 1', { dismissed: true }); }
    });
    await userEvent.click(await screen.findByRole('button', { name: 'Show more' }));
    await screen.findByText('Item 4');

    await userEvent.click(screen.getByRole('button', { name: /Item 1/ }));
    await userEvent.click(screen.getByRole('button', { name: 'Dismiss' }));
    await waitFor(() => expect(calls.filter(c => c.url.pathname === '/v1/profiles/p/now').length).toBeGreaterThan(2));

    await waitFor(() => expect(screen.queryByText('Item 4')).toBeNull());
    expect(screen.getAllByText('Item 3')).toHaveLength(1);
    expect(screen.getAllByText('Item 2')).toHaveLength(1);
    expect(errors.mock.calls.flat().join(' ')).not.toMatch(/same key|act\(/);
  });

  it('nowRowRendersTheChip', async () => {
    const citation = { documentId: 'd1', format: 'pdf', title: 'Lease.pdf', part: 1, label: 'page 2', locator: { page: 2 } };
    show({
      '/v1/profiles/p/now': response([{ items: [item('a', 'Rent is due on the 1st', { citation })] }]),
      '/v1/profiles/p/documents/d1': { document: { id: 'd1' }, parts: [] },
      '/v1/document-formats': [{ id: 'pdf', displayName: 'PDF', extensions: ['pdf'], inlineViewable: true }]
    });
    expect(await screen.findByRole('link', { name: /Lease\.pdf · page 2/ })).toHaveAttribute('href', '/p/p/documents/d1?part=1');
  });
});
