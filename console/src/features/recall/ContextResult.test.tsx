import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import type { ContextResponse } from '../../api/context';
import { mockApi, renderAt, reply } from '../../test/render';
import { CommandPalette } from '../shell/CommandPalette';
import { RecallPage } from './RecallPage';

afterEach(() => vi.restoreAllMocks());

const path = '/v1/profiles/p/context';
const expand = path + '/expand';
const included = '001234567890123456789012345678';
const omitted = '987654321098765432109876543210';
const context: ContextResponse = {
  text: `Historical snapshot\n[profile: work · own · ${included}] <b>Keep this</b>  \n1 more · memory_get("${omitted}")`,
  tokens: 1423, tokenBudget: 1500, tokenizer: 'o200k_base',
  temporal: { asOf: null, knownAsOf: null, snapshotSequence: 7, limitations: ['Historical snapshot'] },
  pieces: [{ handle: included, owner: 'work', reason: 'rrf:fts_memory', tokens: 1400 }],
  omissions: [{ handle: omitted, reason: 'budget', tokens: 340 }],
  omissionsTruncated: false
};

function askContext() {
  renderAt('/p/:profile/recall', '/p/p/recall?mode=context&q=SQLite', <RecallPage />);
  fireEvent.click(screen.getByRole('button', { name: /Ask/ }));
}

it('opens Context from the command palette even when already on Recall', async () => {
  mockApi({ '/v1/profiles': [] });
  const close = vi.fn();
  renderAt('/p/:profile/recall', '/p/p/recall', <><RecallPage /><CommandPalette onClose={close} /></>);
  const search = screen.getByRole('combobox');
  fireEvent.change(search, { target: { value: 'context' } });
  fireEvent.keyDown(search, { key: 'Enter' });
  expect(close).toHaveBeenCalled();
  expect(await screen.findByRole('button', { name: 'Context', pressed: true })).toBeVisible();
  expect(screen.getByTestId('location')).toHaveTextContent('/p/p/recall?mode=context');
});

it('cancels a pending context request when leaving Context mode', async () => {
  const fetch = vi.spyOn(globalThis, 'fetch').mockImplementation((_url, init) => new Promise((_resolve, reject) => {
    init?.signal?.addEventListener('abort', () => reject(new DOMException('Cancelled', 'AbortError')));
  }));
  askContext();
  await waitFor(() => expect(fetch).toHaveBeenCalledOnce());
  const signal = fetch.mock.calls[0][1]?.signal;
  expect(signal?.aborted).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Analyzed' }));
  await waitFor(() => expect(signal?.aborted).toBe(true));
  expect(screen.getByText('Retrieval trace')).toBeVisible();
  expect(screen.queryByRole('alert')).toBeNull();
});

it('copies the exact measured text, keeps markup inert and links citations through the owner', async () => {
  const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
  const calls = mockApi({
    [path]: { ...context, pieces: [{ ...context.pieces[0],
      citation: { documentId: 'design', format: 'pdf', title: 'Architecture', label: 'p. 3', part: 2 } }] },
    '/v1/document-formats': [],
    '/v1/profiles/work/documents/design': {}
  });
  askContext();
  expect(await screen.findByText('1,423 / 1,500 tokens')).toBeVisible();
  expect(screen.getByRole('progressbar')).toHaveAttribute('max', '1500');
  expect(screen.getByRole('spinbutton', { name: 'Token budget' })).toHaveValue(1500);
  expect(screen.queryByText('Retrieval trace')).toBeNull();
  expect(screen.queryByText('top 10 ▾')).toBeNull();
  expect(screen.getByText('rrf:fts_memory')).toBeVisible();
  expect(screen.getByRole('link', { name: /Architecture/ })).toHaveAttribute('href', '/p/work/documents/design?part=2');
  const pre = screen.getByRole('region', { name: 'Context preview' }).querySelector('pre');
  expect(pre?.textContent).toBe(context.text);
  expect(pre?.childElementCount).toBe(0);
  const request = calls.find(c => c.url.pathname === path)!.init!;
  expect(request.method).toBe('POST');
  expect(JSON.parse(String(request.body))).toEqual({ query: 'SQLite', tokenBudget: 1500, asOf: null, knownAsOf: null, usage: { reports: ['applied'] } });
  fireEvent.click(screen.getByRole('button', { name: 'Copy context' }));
  expect(write).toHaveBeenCalledWith(context.text);
  expect(await screen.findByText('Context copied')).toBeVisible();
});

it('validates budgets for shortcuts too, passes temporal cutoffs and keeps ordinary recall separate', async () => {
  const calls = mockApi({
    [path]: { ...context, tokenBudget: 800, text: '', tokens: 0, omissions: [], pieces: [] },
    '/v1/profiles/p/recall': { memories: [], answer: null }
  });
  renderAt('/p/:profile/recall', '/p/p/recall?q=SQLite', <RecallPage />);
  fireEvent.click(screen.getByRole('button', { name: 'Context' }));
  const budget = screen.getByRole('spinbutton');
  for (const value of ['', '0', '-1', '2.5', '16385']) {
    fireEvent.change(budget, { target: { value } });
    expect(screen.getByRole('button', { name: /Ask/ })).toBeDisabled();
    fireEvent.keyDown(window, { key: 'Enter', ctrlKey: true });
  }
  fireEvent.change(budget, { target: { value: '800' } });
  fireEvent.click(screen.getByRole('button', { name: /as of: now/ }));
  const world = '2025-03-04T14:00';
  const known = '2025-03-05T14:00';
  fireEvent.change(screen.getByLabelText(/World time/), { target: { value: world } });
  fireEvent.change(screen.getByLabelText(/Known as of/), { target: { value: known } });
  fireEvent.click(screen.getByRole('button', { name: 'Apply' }));
  fireEvent.click(screen.getByRole('button', { name: /Ask/ }));
  expect(await screen.findByText('No memory matched this question.')).toBeVisible();
  expect(screen.queryByText('Copy context')).toBeNull();
  const requests = calls.filter(c => c.url.pathname === path);
  expect(requests).toHaveLength(1);
  expect(JSON.parse(String(requests[0].init?.body))).toEqual({
    query: 'SQLite', tokenBudget: 800, asOf: new Date(world).toISOString(), knownAsOf: new Date(known).toISOString(),
    usage: { reports: ['applied'] }
  });
  fireEvent.click(screen.getByRole('button', { name: 'Evidence' }));
  expect(screen.queryByText('Agent context')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'SQLite' }));
  await screen.findByText('No memory matched this question.');
  const recall = calls.find(c => c.url.pathname.endsWith('/recall'))!;
  expect(JSON.parse(String(recall.init?.body))).toMatchObject({ mode: 'evidence', limit: 10 });
  expect(recall.init?.body).not.toContain('tokenBudget');
});

it('expands omitted and adjacent pieces in the requesting profile and preserves the original copy', async () => {
  const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
  const first = { ...context, text: 'Expanded text', pieces: [{ ...context.pieces[0], handle: omitted }],
    omissions: [{ handle: 'next-id', tokens: 70, reason: 'next' }] };
  const calls = mockApi({
    [path]: context,
    [expand]: vi.fn().mockReturnValueOnce(first).mockReturnValueOnce({
      ...first, text: 'Next passage', omissions: [{ handle: 'previous-id', tokens: 30, reason: 'previous' }]
    })
  });
  askContext();
  fireEvent.click(await screen.findByText('1 omitted'));
  fireEvent.click(screen.getByRole('button', { name: 'Open omitted piece 1' }));
  const dialog = within(screen.getByRole('dialog'));
  expect(await dialog.findByText('Expanded text')).toBeVisible();
  fireEvent.click(dialog.getByText('Copy piece'));
  expect(write).toHaveBeenCalledWith('Expanded text');
  fireEvent.click(dialog.getByRole('button', { name: /Next/ }));
  expect(await dialog.findByText('Next passage')).toBeVisible();
  expect(dialog.getByRole('button', { name: /Previous/ })).toBeVisible();
  fireEvent.click(dialog.getByRole('button', { name: 'Close' }));
  fireEvent.click(screen.getByText('Copy context'));
  expect(write).toHaveBeenLastCalledWith(context.text);
  expect(calls.filter(c => c.url.pathname === expand).map(c => JSON.parse(String(c.init?.body)))).toEqual([
    { handle: omitted, tokenBudget: 1500 }, { handle: 'next-id', tokenBudget: 1500 }
  ]);
});

it('offers the required expansion budget without changing the original budget, even when nothing fit', async () => {
  const calls = mockApi({
    [path]: { ...context, text: '1 more', pieces: [], tokens: 3, omissionsTruncated: true },
    [expand]: vi.fn().mockReturnValueOnce(reply(422, { minimumBudget: 1900, message: 'Too small' }))
      .mockReturnValueOnce({ ...context, text: 'A longer piece', tokenBudget: 1900, omissions: [] })
  });
  askContext();
  expect(await screen.findByText(/No whole piece fit/)).toBeVisible();
  expect(screen.getByText(/Only the first/)).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: 'Open omitted piece 1' }));
  fireEvent.click(await screen.findByText('Open with 1,900 tokens'));
  expect(await screen.findByText('A longer piece')).toBeVisible();
  expect(JSON.parse(String(calls.at(-1)?.init?.body))).toEqual({ handle: omitted, tokenBudget: 1900 });
  expect(screen.getByText('3 / 1,500 tokens')).toBeVisible();
});

it.each([[410, 'expired'], [404, 'unavailable']] as const)('explains a %i when opening a selected piece', async (status, message) => {
  mockApi({ [path]: context, [expand]: reply(status, {}) });
  askContext();
  fireEvent.click(await screen.findByRole('button', { name: 'Open included piece 1' }));
  expect(await screen.findByRole('alert')).toHaveTextContent(message);
});

it('links to the original above the cap and explains denied clipboard access', async () => {
  vi.spyOn(navigator.clipboard, 'writeText').mockRejectedValue(new Error('denied'));
  mockApi({ [path]: context, [expand]: reply(422, { minimumBudget: 18000, original: '/v1/profiles/work/memories/m1' }) });
  askContext();
  fireEvent.click(await screen.findByText('Copy context'));
  expect(await screen.findByText('Clipboard unavailable')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: 'Open included piece 1' }));
  expect(await screen.findByText('Open original memory')).toHaveAttribute('href', '/p/work/memories/m1');
  expect(screen.queryByText(/Open with/)).toBeNull();
});

it('confirms a measured answer once it is shown and lets the person mark a piece as used', async () => {
  const calls = mockApi({
    [path]: { ...context, deliveryId: 'd1', measured: true },
    [`${path}/deliveries/d1/ack`]: {}, '/v1/profiles/p/usage/events': {}
  });
  askContext();
  fireEvent.click(await screen.findByRole('button', { name: 'I used piece 1' }));
  expect(await screen.findByText('Marked as used')).toBeVisible();
  const posted = calls.filter(c => c.init?.method === 'POST').map(c => c.url.pathname);
  expect(posted).toEqual([path, `${path}/deliveries/d1/ack`, '/v1/profiles/p/usage/events']);
  expect(JSON.parse(String(calls.at(-1)!.init!.body))).toEqual({ receipt: 'd1', events: [{ handle: included, signal: 'applied' }] });
});

it('confirms and offers nothing when the profile does not count usage', async () => {
  const calls = mockApi({ [path]: context });
  askContext();
  await screen.findByText('1,423 / 1,500 tokens');
  expect(screen.queryByText('I used this')).toBeNull();
  expect(calls.filter(c => c.url.pathname.includes('deliveries'))).toHaveLength(0);
});
