import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { SourceChange, SourceComparison, SourceStatement } from '../../api/sourceChanges';
import { mockApi, renderAt, reply } from '../../test/render';
import { SourceChangesCard, SourceChangesDrawer } from './SourceChanges';

afterEach(() => vi.restoreAllMocks());

const NOW = new Date().toISOString();
const change = (over: Partial<SourceChange> = {}): SourceChange => ({
  id: 'c1', sourceId: 'supplier', item: 'contract', part: '', state: 'disputed', pending: true, updates: 1, recordedAt: NOW, updatedAt: NOW, memoryId: 'mine', ...over
});
const said = (id: string, content: string): SourceStatement => ({ memoryId: id, revisionId: `r-${id}`, content, date: '2026-06-01T00:00:00Z', holds: true });
const comparison = (over: Partial<SourceComparison> = {}): SourceComparison => ({
  change: change(), previous: [said('may', 'Renews May 31')], previousAvailable: true, latest: [said('july', 'Renews July 31')],
  current: said('mine', 'Renews June 30'), version: 'v1', ...over
});
const API = '/v1/profiles/p/source-changes';
const body = (call?: { init?: RequestInit }) => JSON.parse(String(call?.init?.body));

function show(routes: Record<string, unknown>, element = <SourceChangesDrawer profile="p" source="supplier" onClose={() => {}} />) {
  const calls = mockApi({ [API]: { changes: [change()], nextCursor: null }, [`${API}/c1`]: comparison(), ...routes });
  renderAt('/p/:profile', '/p/p', element);
  return calls;
}

describe('source changes', () => {
  it('comparesAllThreeAndKeepsOnlyAfterThePreview', async () => {
    let done = false;
    const calls = show({
      [`${API}/c1`]: () => (done ? comparison({ change: change({ pending: false, resolution: 'keep' }), version: undefined }) : comparison()),
      [`${API}/c1/preview`]: { action: 'keep', effects: ['Your correction stays as it is.'], previewToken: 't1' },
      [`${API}/c1/apply`]: () => { done = true; return { action: 'keep', memoryId: 'mine' }; }
    });
    const user = userEvent.setup();
    const card = await screen.findByRole('article', { name: 'Comparison: contract' });
    expect(within(within(card).getByRole('region', { name: 'Source before' })).getByText('Renews May 31')).toBeInTheDocument();
    expect(within(within(card).getByRole('region', { name: 'Source now' })).getByText('Renews July 31')).toBeInTheDocument();
    expect(within(within(card).getByRole('region', { name: 'Your value' })).getByText('Renews June 30')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Continue' }));
    expect(await screen.findByText('Your correction stays as it is.')).toBeInTheDocument();
    expect(calls.some(c => c.url.pathname.endsWith('/apply'))).toBe(false);
    await user.click(screen.getByRole('button', { name: 'Confirm' }));

    expect(await screen.findByText('you kept your correction')).toBeInTheDocument();
    expect(body(calls.find(c => c.url.pathname.endsWith('/apply')))).toEqual({ action: 'keep', version: 'v1', previewToken: 't1' });
    expect(screen.queryByRole('button', { name: 'Continue' })).toBeNull();
  });

  it('keepsTheTextAndReloadsWhenTheSourceChangedAgain', async () => {
    const calls = show({ [`${API}/c1/preview`]: () => reply(409, { error: 'conflict', message: 'Read it again' }) });
    const user = userEvent.setup();
    await user.click(await screen.findByRole('radio', { name: 'Revise mine' }).catch(() => screen.getByRole('button', { name: 'Revise mine' })));
    await user.clear(screen.getByRole('textbox'));
    await user.type(screen.getByRole('textbox'), 'Renews July 15');
    await user.click(screen.getByRole('button', { name: 'Continue' }));

    expect(await screen.findByText('This changed meanwhile')).toBeInTheDocument();
    expect(screen.getByRole('textbox')).toHaveValue('Renews July 15');
    await waitFor(() => expect(calls.filter(c => c.url.pathname.endsWith('/c1'))).toHaveLength(2));
  });

  it('asksWhichStatementAConflictIsWithAndDropsAPreviewThatNoLongerFits', async () => {
    const calls = show({
      [`${API}/c1`]: comparison({ latest: [said('july', 'Renews July 31'), said('fee', 'The fee is 40')] }),
      [`${API}/c1/preview`]: { action: 'flag', effects: ['Both stay.'], previewToken: 't1' }
    });
    const user = userEvent.setup();
    await user.click(await screen.findByRole('radio', { name: 'Report conflict' }).catch(() => screen.getByRole('button', { name: 'Report conflict' })));
    await user.type(screen.getByRole('textbox'), 'Two dates');
    expect(screen.getByRole('button', { name: 'Continue' })).toBeDisabled();
    await user.selectOptions(screen.getByRole('combobox'), 'Renews July 31');
    await user.click(screen.getByRole('button', { name: 'Continue' }));
    expect(await screen.findByText('Both stay.')).toBeInTheDocument();
    expect(body(calls.find(c => c.url.pathname.endsWith('/preview')))).toEqual({ action: 'flag', text: 'Two dates', statementRevision: 'r-july', version: 'v1' });

    await user.type(screen.getByRole('textbox'), '!');
    expect(screen.queryByText('Both stay.')).toBeNull();
  });

  it('saysWhenEarlierTextIsUnavailableAndOffersNoConflictWithoutAStatement', async () => {
    show({ [`${API}/c1`]: comparison({ previous: [], previousAvailable: false, latest: [] }) });
    expect(await screen.findByText('Previous text unavailable')).toBeInTheDocument();
    expect(screen.queryByText('Report conflict')).toBeNull();
  });

  it('countsPerSourceAndOpensItsChanges', async () => {
    const calls = show({ [`${API}/counts`]: [{ sourceId: 'supplier', added: 2, changed: 0, disputed: 1, gone: 0, itemsDeleted: 3, pending: 1 }] }, <SourceChangesCard profile="p" />);
    expect(await screen.findByText('1 decision waiting')).toBeInTheDocument();
    expect(screen.getByText('2 new · 1 against your corrections · 3 items deleted')).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole('button', { name: 'Show changes of supplier' }));
    expect(await screen.findByRole('article', { name: 'Comparison: contract' })).toBeInTheDocument();
    expect(calls.find(c => c.url.pathname === API)!.url.searchParams.get('source')).toBe('supplier');
  });

  it('showsNothingForASpaceWithoutChanges', async () => {
    const calls = show({ [`${API}/counts`]: [] }, <SourceChangesCard profile="p" />);
    await waitFor(() => expect(calls).toHaveLength(1));
    expect(screen.queryByText('What changed')).toBeNull();
  });
});
