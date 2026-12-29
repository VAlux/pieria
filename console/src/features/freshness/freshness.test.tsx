import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { Dependency, DependencyTarget, Suggestion } from '../../api/freshness';
import type { Memory } from '../../api/types';
import { mockApi, renderAt, reply } from '../../test/render';
import { FreshnessDrawer, MemoryDependencies } from './Dependencies';
import { SuggestionsDrawer } from './SuggestionsDrawer';

afterEach(() => vi.restoreAllMocks());

const target = (ref: string, label: string, kind: DependencyTarget['kind'] = 'code_file'): DependencyTarget => ({ ref, kind, label });
const CHANGED: Dependency = {
  id: 'd1', profile: 'child', memoryId: 'm1', revisionId: 'r1', memory: 'We retry twice', state: 'needs_review', reason: 'changed',
  granularity: 'file', target: target('t1', 'src/Retry.java'), versionId: 'v1', observationId: 'o1',
  linkedAt: '2026-01-01T00:00:00Z', checkedAt: '2026-02-01T00:00:00Z'
};
const MEMORY: Memory = { id: 'm1', type: 'fact', content: 'We retry twice', topicKey: null, sessionId: null, superseded: false, payload: null, createdAt: null };
const NOW = { asOf: null, knownAsOf: null };
const LIST = '/v1/profiles/child/memories/m1/dependencies';
const sent = (calls: { init?: RequestInit }[]) => calls.filter(c => c.init?.method === 'POST').map(c => JSON.parse(String(c.init!.body)));

describe('MemoryDependencies', () => {
  it('acceptsExactlyTheChangeThatWasShown', async () => {
    let current = CHANGED;
    const calls = mockApi({
      [LIST]: () => ({ dependencies: [current] }),
      '/v1/profiles/child/dependencies/d1/review': () => (current = { ...CHANGED, state: 'current', reason: 'unchanged', versionId: 'v2' })
    });
    renderAt('/p/:profile', '/p/child', <MemoryDependencies profile="child" memory={MEMORY} revisionId="r1" at={NOW} />);
    const card = await screen.findByRole('article', { name: 'File: src/Retry.java' });
    expect(within(card).getByText('needs review')).toBeInTheDocument();
    await userEvent.setup().click(within(card).getByRole('button', { name: 'Still true' }));

    expect(await within(card).findByText('current')).toBeInTheDocument();
    expect(sent(calls)).toEqual([{ action: 'confirm', expectedVersionId: 'v1', expectedObservationId: 'o1' }]);
    expect(within(card).queryByRole('button', { name: 'Still true' })).toBeNull();
  });

  it('offersANewPlaceButNeverAcceptsMissingContent', async () => {
    const moved: Dependency = { ...CHANGED, reason: 'moved', movedTo: target('t2', 'lib/Retry.java') };
    const calls = mockApi({ [LIST]: { dependencies: [moved] }, '/v1/profiles/child/dependencies/d1/review': reply(409, { error: 'conflict', message: 'It changed' }) });
    renderAt('/p/:profile', '/p/child', <MemoryDependencies profile="child" memory={MEMORY} revisionId="r1" at={NOW} />);
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Use new place' }));

    expect(screen.queryByRole('button', { name: 'Still true' })).toBeNull();
    expect(await screen.findByText('It changed')).toBeInTheDocument();
    expect(sent(calls)[0]).toMatchObject({ action: 'relink', target: 't2' });
    await waitFor(() => expect(calls.filter(c => c.url.pathname === LIST)).toHaveLength(2));
  });

  it('linksToASuggestionOrASearchResult', async () => {
    const calls = mockApi({
      [LIST]: (_url: URL, init?: RequestInit) => (init?.method === 'POST' ? reply(201, CHANGED) : { dependencies: [] }),
      '/v1/profiles/child/dependencies/targets': (url: URL) => ({ targets: url.searchParams.get('q') ? [target('t3', 'C#run(1) in C.java', 'code_symbol')] : [target('t1', 'src/Retry.java')] })
    });
    renderAt('/p/:profile', '/p/child', <MemoryDependencies profile="child" memory={MEMORY} revisionId="r1" at={NOW} />);
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Add what this depends on…' }));
    const dialog = screen.getByRole('dialog');
    await user.click(await within(dialog).findByRole('button', { name: /src\/Retry.java/ }));
    await user.type(within(dialog).getByRole('searchbox'), 'run');
    const found = await within(dialog).findByRole('button', { name: /C#run/ });
    expect(within(dialog).getByRole('button', { name: 'Add link' })).toBeDisabled();
    await user.click(found);
    await user.click(within(dialog).getByRole('button', { name: 'Add link' }));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(sent(calls)).toEqual([{ revisionId: 'r1', target: 't3' }]);
  });

  it('isReadOnlyInAPastViewAndShowsNothingWithoutLinks', async () => {
    const at = { asOf: '2026-03-01T00:00:00Z', knownAsOf: null };
    const calls = mockApi({ [LIST]: { dependencies: [{ ...CHANGED, state: 'unknown', reason: 'history' }] } });
    const { unmount } = renderAt('/p/:profile', '/p/child', <MemoryDependencies profile="child" memory={MEMORY} revisionId={null} at={at} />);
    expect(await screen.findByText(/cannot be checked for a past date/)).toBeInTheDocument();
    expect(screen.queryByRole('button')).toBeNull();
    expect(calls[0]!.url.searchParams.get('asOf')).toBe(at.asOf);
    unmount();

    mockApi({ [LIST]: { dependencies: [] } });
    renderAt('/p/:profile', '/p/child', <MemoryDependencies profile="child" memory={MEMORY} revisionId={null} at={at} />);
    expect(screen.queryByText('Depends on')).toBeNull();
  });
});

describe('FreshnessDrawer', () => {
  it('namesTheMemoryAndRemovesALink', async () => {
    let listed = [CHANGED];
    mockApi({
      '/v1/profiles/child/freshness': () => ({ dependencies: listed, nextCursor: null }),
      '/v1/profiles/child/dependencies/d1/review': () => { listed = []; return {}; }
    });
    renderAt('/p/:profile', '/p/child', <FreshnessDrawer profile="child" onClose={() => undefined} />);
    expect(await screen.findByRole('link', { name: 'We retry twice' })).toHaveAttribute('href', '/p/child/memories/m1');
    await userEvent.setup().click(screen.getByRole('button', { name: 'Remove link' }));
    expect(await screen.findByText('Nothing to review any more.')).toBeInTheDocument();
  });
});

describe('SuggestionsDrawer', () => {
  const SUGGESTIONS = '/v1/profiles/work/dependencies/suggestions';
  const suggestion = (n: number): Suggestion => ({ memoryId: `m${n}`, revisionId: `r${n}`, memory: `Decision ${n}`, target: target(`t${n}`, `src/F${n}.java`), fingerprint: `file:${n}` });
  const open = () => renderAt('/p/:profile', '/p/work', <SuggestionsDrawer profile="work" onClose={() => undefined} />);

  it('acceptsEverythingLoadedAndReportsWhatWasStale', async () => {
    const calls = mockApi({
      [SUGGESTIONS]: (url: URL) => (url.searchParams.get('cursor') ? { suggestions: [suggestion(3)], nextCursor: null } : { suggestions: [suggestion(1), suggestion(2)], nextCursor: 'c' }),
      '/v1/profiles/work/dependencies': { outcomes: ['linked', 'stale', 'linked'] }
    });
    open();
    const user = userEvent.setup();
    expect(await screen.findByRole('button', { name: 'Accept' })).toBeDisabled();
    await user.click(await screen.findByRole('button', { name: 'Show more' }));
    await screen.findByText('Decision 3');
    await user.click(screen.getByRole('checkbox', { name: 'Select all 3' }));
    await user.click(screen.getByRole('button', { name: 'Accept 3' }));

    expect(await screen.findByText('2 links accepted')).toBeInTheDocument();
    expect(screen.getByText(/1 changed since it was shown/)).toBeInTheDocument();
    expect(sent(calls)).toEqual([{ items: [1, 2, 3].map(n => ({ revisionId: `r${n}`, target: `t${n}`, fingerprint: `file:${n}` })) }]);
  });

  it('sendsNoMoreThanTheDaemonTakesAtOnce', async () => {
    const calls = mockApi({
      [SUGGESTIONS]: { suggestions: Array.from({ length: 201 }, (_, n) => suggestion(n)), nextCursor: null },
      '/v1/profiles/work/dependencies': (_url: URL, init?: RequestInit) => ({ outcomes: JSON.parse(String(init!.body)).items.map(() => 'linked') })
    });
    open();
    const user = userEvent.setup();
    await user.click(await screen.findByRole('checkbox', { name: 'Select all 201' }));
    await user.click(screen.getByRole('button', { name: 'Accept 201' }));
    expect(await screen.findByText('201 links accepted')).toBeInTheDocument();
    expect(sent(calls).map(body => body.items.length)).toEqual([200, 1]);
  });

  it('dismissesOnlyWhatIsSelected', async () => {
    const calls = mockApi({ [SUGGESTIONS]: { suggestions: [suggestion(1), suggestion(2)], nextCursor: null }, '/v1/profiles/work/dependencies/dismissals': {} });
    open();
    const user = userEvent.setup();
    await user.click(await screen.findByRole('checkbox', { name: /Decision 2/ }));
    await user.click(screen.getByRole('button', { name: 'Dismiss 1' }));
    await waitFor(() => expect(calls.filter(c => c.url.pathname === SUGGESTIONS)).toHaveLength(2));
    expect(sent(calls)[0].items.map((i: { revisionId: string }) => i.revisionId)).toEqual(['r2']);
  });
});
