import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { Memory } from '../../api/types';
import { mockApi, renderAt, reply } from '../../test/render';
import { MemoryFolders } from './Folders';

afterEach(() => vi.restoreAllMocks());

const MEMORY: Memory = { id: 'm1', type: 'fact', content: 'No Spring here', topicKey: null, sessionId: null, superseded: false, payload: null, createdAt: null };
const NOW = { asOf: null, knownAsOf: null };
const LIST = '/v1/profiles/work/memories/m1/folders';
const REPOSITORIES = '/v1/profiles/work/code/repositories';
const one = { repositoryId: 'a', root: '/src/one' }, two = { repositoryId: 'b', root: '/src/two' };
const link = { id: 'f1', memoryId: 'm1', repositoryId: 'a', path: 'app/src', linkedAt: '2026-01-01T00:00:00Z' };
const open = (at: { asOf: string | null; knownAsOf: string | null } = NOW, revisionId: string | null = 'r1') =>
  renderAt('/p/:profile', '/p/work', <MemoryFolders profile="work" memory={MEMORY} revisionId={revisionId} at={at} />);

describe('MemoryFolders', () => {
  it('addsAFolderOfTheChosenCheckoutAndRemovesIt', async () => {
    let folders: unknown[] = [];
    const calls = mockApi({
      [REPOSITORIES]: { repositories: [one, two] },
      [LIST]: (_url: URL, init?: RequestInit) => {
        if (init?.method !== 'POST') return { folders };
        folders = [{ ...link, repositoryId: 'b' }];
        return reply(201, folders[0]);
      },
      '/v1/profiles/work/folders/f1': () => { folders = []; return {}; }
    });
    open();
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Add a folder this matters in…' }));
    const dialog = screen.getByRole('dialog');
    expect(within(dialog).getByRole('button', { name: 'Add folder' })).toBeDisabled();
    await user.selectOptions(within(dialog).getByRole('combobox', { name: 'Checkout' }), 'b');
    await user.type(within(dialog).getByRole('textbox', { name: 'Folder' }), './app/src/{Enter}');

    expect(await screen.findByText('app/src in /src/two')).toBeInTheDocument();
    expect(JSON.parse(String(calls.find(c => c.init?.method === 'POST')!.init!.body))).toEqual({ revisionId: 'r1', path: 'app/src', repositoryId: 'b' });
    await user.click(screen.getByRole('button', { name: 'Remove folder app/src' }));
    await waitFor(() => expect(screen.queryByText(/app\/src/)).toBeNull());
  });

  it('saysWhyAFolderWasRefused', async () => {
    mockApi({
      [REPOSITORIES]: { repositories: [one] },
      [LIST]: (_url: URL, init?: RequestInit) => (init?.method === 'POST' ? reply(404, { error: 'not_found', message: 'No indexed file lies under that folder' }) : { folders: [] })
    });
    open();
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Add a folder this matters in…' }));
    expect(screen.queryByRole('combobox')).toBeNull();
    await user.type(screen.getByRole('textbox', { name: 'Folder' }), 'nowhere');
    await user.click(screen.getByRole('button', { name: 'Add folder' }));
    expect(await screen.findByText('No indexed file lies under that folder')).toBeInTheDocument();
  });

  it('isReadOnlyInAPastViewAndAbsentWithoutScannedCode', async () => {
    mockApi({ [REPOSITORIES]: { repositories: [one] }, [LIST]: { folders: [link] } });
    const { unmount } = open({ asOf: '2026-03-01T00:00:00Z', knownAsOf: null }, null);
    expect(await screen.findByText('app/src')).toBeInTheDocument();
    expect(screen.queryByRole('button')).toBeNull();
    unmount();

    const calls = mockApi({ [REPOSITORIES]: { repositories: [] }, [LIST]: { folders: [] } });
    open();
    await waitFor(() => expect(calls).toHaveLength(2));
    expect(screen.queryByRole('region')).toBeNull();
  });
});
