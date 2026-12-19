import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { CurationList } from './CurationList';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const entry = (title: string, prior: number, action: string | null, over: object = {}) => ({
  id: title, title, name: title, prior, support: 7, places: 3, share: 0.25, action, decidedTitle: null, intoId: null, intoTitle: null,
  reason: null, decidedAt: null, waiting: action === null, state: 'hidden', parentId: null, parentTitle: null, ...over
});

const entries = [
  entry('Gamma', 0.4, 'drop', { reason: 'too thin' }),
  entry('Alpha system', 0.9, 'topic', { id: 'Alpha', name: 'Alpha', reason: 'central', decidedTitle: 'Alpha system', state: 'page' }),
  entry('Beta', 0.6, 'merge', { reason: 'same family', intoId: 'Alpha', intoTitle: 'Alpha' }),
  entry('Epsilon', 0.5, 'topic', { reason: 'over the budget', state: 'glossary', parentId: 'Alpha', parentTitle: 'Alpha system', share: 12.345 }),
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
    expect(await rows()).toEqual(['Alpha system renamed from Alpha', 'Beta', 'Epsilon', 'Gamma', 'Delta']);
    expect(screen.getByText('renamed from Alpha')).toBeInTheDocument();
    expect(screen.queryByText('renamed from Beta')).not.toBeInTheDocument();

    const cells = (title: string) => within(screen.getAllByRole('row').find(r => within(r).queryAllByRole('cell')[0]?.textContent === title)!)
      .getAllByRole('cell').map(c => c.textContent);
    const columns = screen.getAllByRole('columnheader').map(h => h.textContent);
    const result = columns.indexOf('Result');
    const share = columns.indexOf('Share');
    expect(cells('Epsilon')[result]).toBe('glossary under Alpha system');
    expect(cells('Beta')[result]).toBe('hidden');
    expect(cells('Epsilon')[share]).toBe('12.3%');
    expect(cells('Beta')[share]).toBe('0.3%');

    await userEvent.selectOptions(screen.getByRole('combobox', { name: 'Filter by decision' }), 'drop');
    expect(await rows()).toEqual(['Gamma']);
    expect(screen.getByText('too thin')).toBeInTheDocument();
    expect(screen.queryByText('central')).not.toBeInTheDocument();

    await userEvent.selectOptions(screen.getByRole('combobox', { name: 'Filter by decision' }), 'waiting');
    expect(await rows()).toEqual(['Delta']);
  });
});
