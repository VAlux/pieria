import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { Conflict, ConflictVersion } from '../../api/conflicts';
import type { Memory, TemporalValidity } from '../../api/types';
import { mockApi, renderAt, reply } from '../../test/render';
import { ConflictNoticeLine, DisputedButton } from './ConflictDrawer';
import { MemoryConflicts } from './MemoryConflicts';

afterEach(() => vi.restoreAllMocks());

const side = (id: string, excerpt: string, origin: unknown = null) => ({
  memoryId: id, revisionId: `r-${id}`, type: 'fact', excerpt, origin, citation: null, validFrom: '2026-01-01T00:00:00Z', validTo: null
});
const version = (id: string, action: ConflictVersion['action'], explanation: string | null = null): ConflictVersion => ({
  id, action, author: 'person', reason: 'Two dates', explanation, recordedFrom: '2026-02-01T00:00:00Z', recordedTo: null
});
const OPEN = {
  id: 'c1', profile: 'child', state: 'open', version: version('v1', 'open'),
  left: side('m1', 'Ships in May'),
  right: side('m2', 'Ships in July', { sourceId: 'jira-a', harvester: 'jira', externalId: 'ACME-1', url: null, trust: 'untrusted' })
} as Conflict;
const EXPLAINED = { ...OPEN, state: 'explained', version: version('v2', 'explain', 'It slipped'), versions: [version('v1', 'open'), version('v2', 'explain', 'It slipped')] } as Conflict;
const memory = (id: string, content: string): Memory => ({
  id, type: 'fact', content, topicKey: null, sessionId: null, superseded: false, payload: null, createdAt: null,
  validity: [{ assertionId: `a-${id}`, revisionId: `r-${id}`, validFrom: null, validTo: null } as TemporalValidity]
});

describe('ConflictDrawer', () => {
  it('comparesBothSidesInTheOwningProfileAndExplainsWithTheVersionShown', async () => {
    let current: Conflict = { ...OPEN, versions: [OPEN.version] };
    const calls = mockApi({
      '/v1/profiles/child/conflicts/c1': () => current,
      '/v1/profiles/child/conflicts/c1/explain': () => (current = EXPLAINED)
    });
    renderAt('/p/:profile', '/p/parent', <ConflictNoticeLine profile="parent" notices={[{ memoryIds: ['m1'], conflict: OPEN }]} />);
    const user = userEvent.setup();

    await user.click(screen.getByRole('button', { name: 'Disputed' }));
    const card = await screen.findByRole('article', { name: 'Conflict: Two dates' });
    expect(within(card).getByText('Ships in May')).toBeInTheDocument();
    expect(within(card).getByText('Ships in July')).toBeInTheDocument();
    expect(within(card).getByText(/untrusted · jira/)).toBeInTheDocument();
    expect(within(card).getAllByRole('link', { name: 'Open memory' })[0]).toHaveAttribute('href', '/p/child/memories/m1');

    await user.type(within(card).getByRole('textbox'), 'It slipped');
    await user.click(within(card).getByRole('button', { name: 'Mark as explained' }));

    expect(await within(card).findByText('explained')).toBeInTheDocument();
    const sent = calls.find(c => c.url.pathname.endsWith('/explain'))!;
    expect(JSON.parse(String(sent.init?.body))).toEqual({ expectedVersionId: 'v1', explanation: 'It slipped' });
    await user.click(within(card).getByRole('button', { name: 'History (2)' }));
    expect(within(card).getAllByRole('listitem')).toHaveLength(2);
  });

  it('keepsTheTextAndReloadsWhenSomeoneElseChangedTheConflict', async () => {
    const calls = mockApi({
      '/v1/profiles/child/conflicts/c1': OPEN,
      '/v1/profiles/child/conflicts/c1/explain': () => reply(409, { error: 'conflict', message: 'The conflict changed' })
    });
    renderAt('/p/:profile', '/p/child', <DisputedButton profile="child" notices={[{ memoryIds: ['m1'], conflict: OPEN }]} />);
    const user = userEvent.setup();
    await user.click(screen.getByRole('button', { name: 'Disputed' }));
    await user.type(await screen.findByRole('textbox'), 'Mine');
    await waitFor(() => expect(calls.filter(c => c.url.pathname.endsWith('/c1'))).toHaveLength(1));
    await user.click(screen.getByRole('button', { name: 'Mark as explained' }));

    expect(await screen.findByText('The conflict changed')).toBeInTheDocument();
    expect(screen.getByRole('textbox')).toHaveValue('Mine');
    await waitFor(() => expect(calls.filter(c => c.url.pathname.endsWith('/c1'))).toHaveLength(2));
  });

  it('isReadOnlyInAPastView', async () => {
    const calls = mockApi({ '/v1/profiles/child/conflicts': { conflicts: [OPEN], nextCursor: null }, '/v1/profiles/child/conflicts/c1': OPEN });
    renderAt('/p/:profile', '/p/child', <DisputedButton profile="child" memory="m1" at={{ asOf: '2026-03-01T00:00:00Z' }} />);
    await userEvent.setup().click(screen.getByRole('button', { name: 'Disputed' }));

    expect(await screen.findByText(/This is a past view/)).toBeInTheDocument();
    expect(screen.queryByRole('textbox')).toBeNull();
    expect(calls.every(c => c.url.searchParams.get('asOf') === '2026-03-01T00:00:00Z')).toBe(true);
  });

  it('showsNothingWithoutConflicts', () => {
    renderAt('/p/:profile', '/p/child', <ConflictNoticeLine profile="child" notices={undefined} />);
    expect(screen.queryByRole('button')).toBeNull();
  });
});

describe('MemoryConflicts', () => {
  it('reportsAConflictBetweenTheCurrentAssertionsOfTwoMemories', async () => {
    const calls = mockApi({
      '/v1/profiles/child/conflicts': (_url: URL, init?: RequestInit) => (init?.method === 'POST' ? reply(201, OPEN) : { conflicts: [], nextCursor: null }),
      '/v1/profiles/child/memories/search': { items: [{ kind: 'memory', memory: memory('m1', 'Ships in May') }, { kind: 'memory', memory: memory('m2', 'Ships in July') }], nextCursor: null, typeCounts: {}, total: 2 },
      '/v1/profiles/child/memories/m2': memory('m2', 'Ships in July')
    });
    renderAt('/p/:profile', '/p/child', <MemoryConflicts profile="child" memory={memory('m1', 'Ships in May')} revisionId="r-m1" at={{}} />);
    const user = userEvent.setup();

    await user.click(await screen.findByRole('button', { name: 'Report a conflict…' }));
    const dialog = screen.getByRole('dialog', { name: 'Report a conflict' });
    // The memory itself is not offered as its own opposite.
    await user.click(await within(dialog).findByRole('button', { name: /Ships in July/ }));
    expect(within(dialog).queryByRole('button', { name: /Ships in May/ })).toBeNull();
    const submit = within(dialog).getByRole('button', { name: 'Report conflict' });
    expect(submit).toBeDisabled();
    await user.type(within(dialog).getByRole('textbox', { name: 'What disagrees' }), 'Two dates');
    await waitFor(() => expect(submit).toBeEnabled());
    await user.click(submit);

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    const sent = calls.find(c => c.init?.method === 'POST')!;
    expect(JSON.parse(String(sent.init?.body))).toEqual({ leftRevisionId: 'r-m1', rightRevisionId: 'r-m2', reason: 'Two dates' });
  });

  it('marksADisputedMemoryAndCountsExplainedConflictsApart', async () => {
    mockApi({ '/v1/profiles/child/conflicts': { conflicts: [OPEN, { ...EXPLAINED, id: 'c2' }], nextCursor: null } });
    renderAt('/p/:profile', '/p/child', <MemoryConflicts profile="child" memory={memory('m1', 'Ships in May')} revisionId={null} at={{}} />);

    expect(await screen.findByRole('button', { name: 'Disputed' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '1 explained conflict' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Report a conflict…' })).toBeNull();
  });
});
