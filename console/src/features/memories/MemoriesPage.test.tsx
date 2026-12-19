import { describe, expect, it } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render } from '@testing-library/react';
import { MemoriesPage } from './MemoriesPage';
import { Location, mockApi, reply } from '../../test/render';
import { ToastProvider } from '../../ui/overlay';

const now = Date.now();
const iso = (offsetMs: number) => new Date(now + offsetMs).toISOString();
const memory = (id: string, content: string, extra: object = {}) => ({
  id, type: 'fact', content, topicKey: `key.${id}`, sessionId: 's1', superseded: false, payload: '{"source":"test"}', createdAt: iso(-3_600_000), ...extra
});
const revision = (id: string, memoryId: string, content: string, from: number) => ({
  assertionId: `a-${memoryId}`, revisionId: id, memoryId, content, validFrom: iso(from), validTo: null, statedAt: iso(from),
  recordedFrom: iso(from), recordedTo: null, corrects: null, sourceOccurrence: null, invalidated: false, factGroup: 'fact:k',
  sourcePayload: null, conflictEvidence: null
});

function renderMemories(url: string) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const element = <><MemoriesPage /><Location /></>;
  const router = createMemoryRouter([
    { path: '/p/:profile/memories', element },
    { path: '/p/:profile/memories/:memoryId', element },
    { path: '/p/:profile/tasks', element: <Location /> }
  ], { initialEntries: [url] });
  render(<QueryClientProvider client={client}><ToastProvider><RouterProvider router={router} /></ToastProvider></QueryClientProvider>);
  return client;
}

describe('MemoriesPage', () => {
  it('lists memories with type counts and opens one with its validity history', async () => {
    const calls = mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('m1', 'The daemon serves the console') },
          { kind: 'tool-calls', group: { sessionId: 'session-xyz', count: 3, tools: ['Bash'], firstAt: iso(-7_200_000), lastAt: iso(-7_000_000) } },
          { kind: 'memory', memory: memory('m2', 'Embeddings are fixed width') }],
        nextCursor: null, typeCounts: { fact: 2, event: 3, instruction: 0, task: 0, cluster: 0 }, total: 5
      },
      '/v1/profiles/p/memories/m2': { ...memory('m2', 'Embeddings are fixed width'), validity: [], assertions: [] },
      '/v1/profiles/p/memories/m2/history': {
        factGroup: 'fact:k', selectedRevision: null, selectedValidity: null,
        revisions: [revision('r-old', 'm0', 'Embeddings were variable', -86_400_000), revision('r-new', 'm2', 'Embeddings are fixed width', -3_600_000)],
        segments: [
          { assertionId: 'a', revisionId: 'r-old', validFrom: iso(-86_400_000), validTo: iso(-3_600_000), recordedFrom: iso(-3_600_000), recordedTo: null, statedAt: null, sourceOccurrence: null, factGroup: 'fact:k', sourcePayload: null },
          { assertionId: 'a', revisionId: 'r-new', validFrom: iso(-3_600_000), validTo: null, recordedFrom: iso(-3_600_000), recordedTo: null, statedAt: null, sourceOccurrence: null, factGroup: 'fact:k', sourcePayload: null }
        ],
        temporal: { asOf: iso(0), knownAsOf: iso(0), snapshotSequence: 1 }
      },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories');

    const list = await screen.findByRole('region', { name: 'Memory list' });
    expect(await within(list).findByText('The daemon serves the console')).toBeInTheDocument();
    expect(screen.getByRole('group', { name: 'Filter by type' })).toHaveTextContent('All5');
    expect(screen.getByText(/3 commands \(Bash\) grouped/)).toBeInTheDocument();
    expect(screen.getByText('Showing 5 of 5 memories')).toBeInTheDocument();
    const search = calls.find(c => c.url.pathname.endsWith('/memories/search'))!;
    expect(search.url.searchParams.get('groupToolCalls')).toBe('true');
    expect(new Headers(search.init?.headers).get('X-Pieria-Client')).toBe('console');

    await userEvent.click(within(list).getByText('Embeddings are fixed width'));
    await waitFor(() => expect(screen.getByTestId('location').textContent).toBe('/p/p/memories/m2'));
    const detail = screen.getByRole('complementary', { name: 'Memory detail' });
    await waitFor(() => expect(within(detail).getByText('Validity · 2 versions')).toBeInTheDocument());
    expect(within(detail).getByText('valid now')).toBeInTheDocument();
    expect(within(detail).getByText('superseded')).toBeInTheDocument();
    expect(within(detail).getByText('source')).toBeInTheDocument();
  });

  it('sends filters to the server and resets paging', async () => {
    const calls = mockApi({
      '/v1/profiles/p/memories/search': { items: [], nextCursor: null, typeCounts: {}, total: 0 },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories');
    await screen.findByText('No memories match these filters.').catch(() => screen.findByText('This profile has no memories yet.'));

    await userEvent.click(screen.getByRole('button', { name: /^task/ }));
    await waitFor(() => expect(calls.some(c => c.url.searchParams.get('type') === 'task')).toBe(true));
    expect(screen.getByTestId('location').textContent).toBe('/p/p/memories?type=task');
  });

  it('shows a moon with the sleep date only on slept memories', async () => {
    const sleptAt = new Date(2026, 10, 30, 3, 12).toISOString();
    mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('m1', 'Slept one', { sleptAt, sleepRunId: 'run-abcdef123' }) },
          { kind: 'memory', memory: memory('m2', 'Fresh one') }],
        nextCursor: null, typeCounts: { fact: 2 }, total: 2
      },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories');

    const list = await screen.findByRole('region', { name: 'Memory list' });
    await within(list).findByText('Slept one');
    expect(screen.getAllByLabelText(/^Slept /)).toHaveLength(1);
    expect(screen.getByLabelText('Slept 30 Nov 2026, 03:12')).toBeInTheDocument();
  });

  describe('Sleep now', () => {
    const search = {
      items: [{ kind: 'memory', memory: memory('m1', 'Anything') }], nextCursor: null, typeCounts: { fact: 1 }, total: 1
    };
    const status = (neverSlept: number) => ({
      neverSlept, neverSleptCounted: neverSlept, autoEnabled: true, budget: 200, due: true, notDueReason: null, lastRun: null
    });
    const running = { id: 't1', kind: 'sleep', profile: 'p', status: 'RUNNING', lanes: [], startedAtEpochMs: now, errorKind: null, errorMessage: null };

    it('starts a sleep, toasts a link to Tasks and refreshes sleep status and tasks', async () => {
      const calls = mockApi({
        '/v1/profiles/p/memories/search': search,
        '/v1/profiles/p/sessions': { sessions: [] },
        '/v1/profiles/p/sleep': status(12),
        '/v1/profiles/p/sleep/async': reply(202, { taskId: 't9', alreadyRunning: false }),
        '/v1/tasks': { tasks: [] }
      });
      renderMemories('/p/p/memories');

      expect(await screen.findByText('12 not slept yet')).toBeInTheDocument();
      await userEvent.click(screen.getByRole('button', { name: 'Sleep now' }));

      await waitFor(() => expect(calls.some(c => c.url.pathname === '/v1/profiles/p/sleep/async' && c.init?.method === 'POST')).toBe(true));
      expect(await screen.findByText('Sleep started')).toBeInTheDocument();
      await waitFor(() => expect(calls.filter(c => c.url.pathname === '/v1/profiles/p/sleep').length).toBeGreaterThan(1));
      await waitFor(() => expect(calls.filter(c => c.url.pathname === '/v1/tasks').length).toBeGreaterThan(1));

      await userEvent.click(screen.getByRole('button', { name: 'View tasks' }));
      await waitFor(() => expect(screen.getByTestId('location').textContent).toBe('/p/p/tasks'));
    });

    it('is disabled with a hint while a sleep task is running', async () => {
      mockApi({
        '/v1/profiles/p/memories/search': search,
        '/v1/profiles/p/sessions': { sessions: [] },
        '/v1/profiles/p/sleep': status(12),
        '/v1/tasks': { tasks: [running] }
      });
      renderMemories('/p/p/memories');

      const button = await screen.findByRole('button', { name: 'Sleep now' });
      await waitFor(() => expect(button).toBeDisabled());
      expect(screen.getByLabelText('A sleep is already running.')).toBeInTheDocument();
    });

    it('refreshes the count, the moons and the open memory when the running sleep finishes', async () => {
      let finished = false;
      const sleptAt = new Date(2026, 10, 30, 3, 12).toISOString();
      const slept = () => (finished ? { sleptAt, sleepRunId: 'run-abcdef123' } : {});
      mockApi({
        '/v1/profiles/p/memories/search': () => ({
          items: [{ kind: 'memory', memory: memory('m1', 'Anything', slept()) }], nextCursor: null, typeCounts: { fact: 1 }, total: 1
        }),
        '/v1/profiles/p/memories/m1': () => ({ ...memory('m1', 'Anything', slept()), validity: [], assertions: [] }),
        '/v1/profiles/p/sessions': { sessions: [] },
        '/v1/profiles/p/sleep': () => status(finished ? 3 : 12),
        '/v1/tasks': () => ({ tasks: [finished ? { ...running, status: 'SUCCEEDED' } : running] })
      });
      const client = renderMemories('/p/p/memories/m1');
      expect(await screen.findByText('12 not slept yet')).toBeInTheDocument();
      const detail = await screen.findByRole('complementary', { name: 'Memory detail' });
      expect(await within(detail).findByText('Not slept yet')).toBeInTheDocument();
      await waitFor(() => expect(screen.getByRole('button', { name: 'Sleep now' })).toBeDisabled());

      finished = true;
      // Stands in for the 5 s poll of the running task.
      await client.invalidateQueries({ queryKey: ['tasks'] });

      expect(await screen.findByText('3 not slept yet')).toBeInTheDocument();
      const list = screen.getByRole('region', { name: 'Memory list' });
      expect(await within(list).findByLabelText('Slept 30 Nov 2026, 03:12')).toBeInTheDocument();
      const label = await within(detail).findByText('Slept', { selector: 'dt' });
      expect(label.nextElementSibling).toHaveTextContent('Slept 30 Nov 2026, 03:12 · run run-abcd');
    });

    it('is hidden when nothing is waiting and nothing is running', async () => {
      const calls = mockApi({
        '/v1/profiles/p/memories/search': search,
        '/v1/profiles/p/sessions': { sessions: [] },
        '/v1/profiles/p/sleep': status(0),
        '/v1/tasks': { tasks: [] }
      });
      renderMemories('/p/p/memories');
      await within(await screen.findByRole('region', { name: 'Memory list' })).findByText('Anything');
      await waitFor(() => {
        expect(calls.some(c => c.url.pathname === '/v1/profiles/p/sleep')).toBe(true);
        expect(calls.some(c => c.url.pathname === '/v1/tasks')).toBe(true);
      });
      await new Promise(resolve => setTimeout(resolve, 50));
      await waitFor(() => expect(screen.queryByRole('button', { name: 'Sleep now' })).not.toBeInTheDocument());
      expect(screen.queryByText(/not slept yet/)).not.toBeInTheDocument();
    });
  });

  it('shows the sleep stamp and run id in the detail panel, or "Not slept yet"', async () => {
    const sleptAt = new Date(2026, 10, 30, 3, 12).toISOString();
    mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('m1', 'Slept one', { sleptAt, sleepRunId: 'run-abcdef123' }) }],
        nextCursor: null, typeCounts: { fact: 1 }, total: 1
      },
      '/v1/profiles/p/memories/m1': { ...memory('m1', 'Slept one', { sleptAt, sleepRunId: 'run-abcdef123' }), validity: [], assertions: [] },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories/m1');
    const detail = await screen.findByRole('complementary', { name: 'Memory detail' });
    const label = await within(detail).findByText('Slept', { selector: 'dt' });
    expect(label.nextElementSibling).toHaveTextContent('Slept 30 Nov 2026, 03:12 · run run-abcd');
  });

  it('says "Not slept yet" in the detail panel for an unslept memory', async () => {
    mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('m2', 'Fresh one') }], nextCursor: null, typeCounts: { fact: 1 }, total: 1
      },
      '/v1/profiles/p/memories/m2': { ...memory('m2', 'Fresh one'), validity: [], assertions: [] },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories/m2');
    const detail = await screen.findByRole('complementary', { name: 'Memory detail' });
    expect(await within(detail).findByText('Not slept yet')).toBeInTheDocument();
  });

  it('labels a memory derived from outside sources in the detail panel', async () => {
    const derivedFrom = [{ sourceId: 'jira-a', harvester: 'jira', trust: 'untrusted' }, { sourceId: 'doc-1', harvester: 'document', trust: 'untrusted' }];
    mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('c1', 'Tickets close fast', { type: 'cluster', derivedFrom }) }],
        nextCursor: null, typeCounts: { cluster: 1 }, total: 1
      },
      '/v1/profiles/p/memories/c1': { ...memory('c1', 'Tickets close fast', { type: 'cluster', derivedFrom }), validity: [], assertions: [] },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories/c1');
    const detail = await screen.findByRole('complementary', { name: 'Memory detail' });
    const label = await within(detail).findByText('Derived from', { selector: 'dt' });
    expect(label.nextElementSibling).toHaveTextContent('untrusted · jira · jira-a, untrusted · document · doc-1');
  });

  it('labels an outside memory with its origin in the detail panel and an own one with neither label', async () => {
    const origin = { sourceId: 'jira-a', harvester: 'jira', externalId: 'ACME-1', url: null, trust: 'untrusted' };
    mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('m1', 'Ticket closed', { origin }) }, { kind: 'memory', memory: memory('m2', 'Own one') }],
        nextCursor: null, typeCounts: { fact: 2 }, total: 2
      },
      '/v1/profiles/p/memories/m1': { ...memory('m1', 'Ticket closed', { origin }), validity: [], assertions: [] },
      '/v1/profiles/p/memories/m2': { ...memory('m2', 'Own one'), validity: [], assertions: [] },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories/m1');
    const detail = await screen.findByRole('complementary', { name: 'Memory detail' });
    const label = await within(detail).findByText('Source', { selector: 'dt' });
    expect(label.nextElementSibling).toHaveTextContent('untrusted · jira · ACME-1');
    expect(within(detail).queryByText('Derived from', { selector: 'dt' })).not.toBeInTheDocument();
  });

  it('shows no source labels in the detail panel for an own memory', async () => {
    mockApi({
      '/v1/profiles/p/memories/search': {
        items: [{ kind: 'memory', memory: memory('m2', 'Own one') }], nextCursor: null, typeCounts: { fact: 1 }, total: 1
      },
      '/v1/profiles/p/memories/m2': { ...memory('m2', 'Own one'), validity: [], assertions: [] },
      '/v1/profiles/p/sessions': { sessions: [] }
    });
    renderMemories('/p/p/memories/m2');
    const detail = await screen.findByRole('complementary', { name: 'Memory detail' });
    expect(await within(detail).findByText('Not slept yet')).toBeInTheDocument();
    expect(within(detail).queryByText('Source', { selector: 'dt' })).not.toBeInTheDocument();
    expect(within(detail).queryByText('Derived from', { selector: 'dt' })).not.toBeInTheDocument();
  });
});
