import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import type { Usage, UsageCounts } from '../../api/usage';
import { mockApi, renderAt } from '../../test/render';
import { UsagePage } from './UsagePage';

afterEach(() => vi.restoreAllMocks());

const path = '/v1/profiles/p/usage';
const counts: UsageCounts = { delivered: 10, partial: 0, opened: 3, mentionReporting: 0, mentioned: 0, applyReporting: 6, applied: 2, inspected: 1 };
const usage: Usage = {
  enabled: true, since: '2026-12-30T10:00:00Z', days: 7, dropped: 0,
  totals: [{ actor: 'agent', counts }],
  cohorts: [{ day: '2026-12-30', client: 'cli', actor: 'agent', counts }],
  versions: [{ memoryId: 'm1', revisionId: 'r1', excerpt: 'Cobalt is blue', current: false, actor: 'agent', counts }],
  versionsTruncated: false
};
const show = () => renderAt('/p/:profile/usage', '/p/p/usage', <UsagePage />);

it('counts use only among runs that could report it', async () => {
  mockApi({ [path]: usage });
  show();
  const agents = within(await screen.findByLabelText('Agents'));
  expect(agents.getByText('2 of 6')).toBeVisible();
  expect(agents.getByText('4 runs unmeasured')).toBeVisible();
  expect(agents.getByText('Insufficient data')).toBeVisible();
  expect(screen.queryByLabelText('People')).toBeNull();
  expect(screen.getByRole('link', { name: 'Cobalt is blue' })).toHaveAttribute('href', '/p/p/memories/m1');
  expect(screen.getByText('earlier version')).toBeVisible();
  expect(screen.getByText(/Reports are voluntary/)).toBeVisible();
});

it('points to the switch while nothing is counted', async () => {
  mockApi({ [path]: { ...usage, enabled: false, since: undefined, totals: [], cohorts: [], versions: [] } });
  show();
  expect(await screen.findByRole('link', { name: 'Open profile config' })).toHaveAttribute('href', '/p/p/config');
  expect(screen.queryByText('Clear data…')).toBeNull();
});

it('warns about lost events and clears after asking', async () => {
  const calls = mockApi({ [path]: { ...usage, dropped: 2 } });
  show();
  expect(await screen.findByText(/2 events could not be saved/)).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: 'Clear data…' }));
  expect(calls.some(c => c.init?.method === 'DELETE')).toBe(false);
  fireEvent.click(screen.getByRole('button', { name: 'Clear data' }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  expect(calls.some(c => c.init?.method === 'DELETE' && c.url.pathname === path)).toBe(true);
});
