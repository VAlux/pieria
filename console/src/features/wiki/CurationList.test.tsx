import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { CurationList } from './CurationList';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const entry = (title: string, prior: number, action: string | null, over: object = {}) => ({
  id: title, title, name: title, prior, support: 7, places: 3, share: 0.25, action, decidedTitle: null, intoId: null, intoTitle: null,
  reason: null, decidedAt: null, waiting: action === null, ...over
});

const entries = [
  entry('Gamma', 0.4, 'drop', { reason: 'too thin' }),
  entry('Alpha system', 0.9, 'topic', { id: 'Alpha', name: 'Alpha', reason: 'central', decidedTitle: 'Alpha system' }),
  entry('Beta', 0.6, 'merge', { reason: 'same family', intoId: 'Alpha', intoTitle: 'Alpha' }),
  entry('Delta', 0.1, null)
];

const show = () => {
  mockApi({ '/v1/profiles/p/wiki/curation': { entries } });
  renderAt('/p/:profile/wiki', '/p/p/wiki', <CurationList profile="p" />);
};

describe('CurationList', () => {
  it('lists decisions and filters by action', async () => {
    show();
    const rows = async () => (await screen.findAllByRole('row')).slice(1).map(r => within(r).getAllByRole('cell')[0].textContent);
    expect(await rows()).toEqual(['Alpha system renamed from Alpha', 'Beta', 'Gamma', 'Delta']);
    expect(screen.getByText('renamed from Alpha')).toBeInTheDocument();
    expect(screen.queryByText('renamed from Beta')).not.toBeInTheDocument();

    await userEvent.selectOptions(screen.getByRole('combobox', { name: 'Filter by decision' }), 'drop');
    expect(await rows()).toEqual(['Gamma']);
    expect(screen.getByText('too thin')).toBeInTheDocument();
    expect(screen.queryByText('central')).not.toBeInTheDocument();

    await userEvent.selectOptions(screen.getByRole('combobox', { name: 'Filter by decision' }), 'waiting');
    expect(await rows()).toEqual(['Delta']);
  });
});
