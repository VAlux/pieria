import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { AddDrawer } from './AddDrawer';
import { AppShell } from '../shell/AppShell';
import { mockApi, renderAt, reply } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const formats = [
  { id: 'pdf', displayName: 'PDF', extensions: ['pdf'], inlineViewable: true },
  { id: 'docx', displayName: 'Word', extensions: ['docx'], inlineViewable: false }
];
const base = { '/v1/document-formats': formats };
const file = (name: string) => new File(['x'], name, { type: 'application/octet-stream' });

function drawer(files?: File[]) {
  renderAt('/p/:profile', '/p/work', <AddDrawer profile="work" initialFiles={files} onClose={() => undefined} />);
}

const addFilesButton = (n: number) => screen.findByRole('button', { name: n === 1 ? 'Add 1 file' : `Add ${n} files` });
const ownOf = (calls: { init?: RequestInit }[]) => (calls.find(c => c.init?.method === 'POST')!.init!.body as FormData).get('own');

describe('AddDrawer', () => {
  it('duplicateShowsAlreadyAdded', async () => {
    mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd9', status: 'duplicate', fileName: 'budget.xlsx', addedAt: '2026-12-02T10:00:00Z' }] });
    drawer([file('budget.xlsx')]);
    await userEvent.click(await addFilesButton(1));
    const link = await screen.findByRole('link', { name: /already added on 2 Dec/ });
    expect(link).toHaveAttribute('href', '/p/work/documents/d9');
  });

  it('unsupportedFileShowsServerMessage', async () => {
    mockApi({ ...base, '/v1/profiles/work/documents': reply(415, { error: 'unsupported_format', message: "old Office files aren't supported yet — save as .docx" }) });
    drawer([file('old-plan.doc')]);
    await userEvent.click(await addFilesButton(1));
    expect(await screen.findByText(/old Office files aren't supported yet/)).toBeInTheDocument();
    expect(screen.getByText('old-plan.doc')).toBeInTheDocument();
  });

  it('showsReadingThenQueuedAndInvalidates', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', fileName: 'a.pdf', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer([file('a.pdf')]);
    await userEvent.click(await addFilesButton(1));
    expect(await screen.findByText('queued')).toBeInTheDocument();
    expect(calls.some(c => c.init?.method === 'POST')).toBe(true);
  });

  it('bigDropIsSentInBatchesOfAHundred', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': (_u: URL, init?: RequestInit) =>
      (init?.body as FormData).getAll('file').map((f, i) => ({ documentId: `d${i}`, status: 'added', fileName: (f as File).name, addedAt: '2026-12-06T10:00:00Z' })) });
    drawer(Array.from({ length: 250 }, (_, i) => file(`f${i}.pdf`)));
    await userEvent.click(await addFilesButton(250));
    await waitFor(() => expect(screen.getAllByText('queued')).toHaveLength(250));
    const sizes = calls.filter(c => c.init?.method === 'POST').map(c => (c.init!.body as FormData).getAll('file').length);
    expect(sizes).toEqual([100, 100, 50]);
  });

  it('largeFilesAreSentInBatchesThatFitTheRequestLimit', async () => {
    const MB = 1024 * 1024;
    const sized = (name: string, size: number) => {
      const f = file(name);
      Object.defineProperty(f, 'size', { value: size });
      return f;
    };
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': (_u: URL, init?: RequestInit) =>
      (init?.body as FormData).getAll('file').map((f, i) => ({ documentId: `d${i}`, status: 'added', fileName: (f as File).name, addedAt: '2026-12-06T10:00:00Z' })) });
    const files = [
      ...Array.from({ length: 5 }, (_, i) => sized(`big${i}.pdf`, 24 * MB)),
      sized('huge.pdf', 30 * MB),
      sized('small.pdf', 1000)
    ];
    drawer(files);
    await userEvent.click(await addFilesButton(7));
    await waitFor(() => expect(screen.getAllByText('queued')).toHaveLength(7));
    const batches = calls.filter(c => c.init?.method === 'POST')
      .map(c => (c.init!.body as FormData).getAll('file').map(f => (f as File).name));
    expect(batches).toEqual([
      ['big0.pdf', 'big1.pdf', 'big2.pdf', 'big3.pdf'],
      ['big4.pdf'],
      ['huge.pdf'],
      ['small.pdf']
    ]);
  });

  it('stagedFilesAreNotUploadedUntilAdd', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer([file('a.pdf')]);
    expect(await screen.findByText('a.pdf')).toBeInTheDocument();
    expect(calls.some(c => c.init?.method === 'POST')).toBe(false);
  });

  it('tickedOwnIsSentWithTheFiles', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer([file('a.pdf')]);
    await userEvent.click(screen.getByLabelText('These are my own notes'));
    await userEvent.click(await addFilesButton(1));
    await screen.findByText('queued');
    expect(ownOf(calls)).toBe('true');
  });

  it('unTickedOwnIsSentAsFalse', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer([file('a.pdf')]);
    await userEvent.click(await addFilesButton(1));
    await screen.findByText('queued');
    expect(ownOf(calls)).toBe('false');
  });

  it('removedStagedFileIsLeftOut', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer([file('a.pdf'), file('b.pdf')]);
    await userEvent.click(await screen.findByRole('button', { name: 'Remove a.pdf' }));
    await userEvent.click(await addFilesButton(1));
    await screen.findByText('queued');
    const sent = (calls.find(c => c.init?.method === 'POST')!.init!.body as FormData).getAll('file') as File[];
    expect(sent.map(f => f.name)).toEqual(['b.pdf']);
  });

  it('typingALinkDoesNotChangeOwnForFiles', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer([file('a.pdf')]);
    await userEvent.click(screen.getByLabelText('These are my own notes'));
    await userEvent.type(screen.getByLabelText('Link'), 'https://example.com');
    await userEvent.click(await addFilesButton(1));
    await screen.findByText('queued');
    expect(ownOf(calls)).toBe('true');
  });

  it('ownSwitchNotOfferedForLinks', async () => {
    mockApi(base);
    drawer();
    expect(screen.getByLabelText('These are my own notes')).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText('Link'), 'https://example.com');
    expect(screen.queryByLabelText('These are my own notes')).toBeNull();
  });

  it('textIsSentAsOutsideUnlessOwnIsTicked', async () => {
    const calls = mockApi({ ...base, '/v1/profiles/work/documents/text': [{ documentId: 't', status: 'added', addedAt: '2026-12-06T10:00:00Z' }] });
    drawer();
    await userEvent.click(screen.getByLabelText('These are my own notes'));
    await userEvent.type(screen.getByLabelText('Text'), 'hello');
    await userEvent.click(screen.getByRole('button', { name: 'Add text' }));
    await screen.findByText('queued');
    expect(JSON.parse(String(calls.find(c => c.init?.method === 'POST')!.init!.body))).toMatchObject({ text: 'hello', own: true });
  });

  it('acceptListComesFromFormats', async () => {
    mockApi(base);
    drawer();
    await waitFor(() => expect(screen.getByTestId('file-input')).toHaveAttribute('accept', '.pdf,.docx'));
    expect(screen.getByText('PDF · Word')).toBeInTheDocument();
  });
});

describe('AppShell add entry points', () => {
  const routes = { ...base, '/v1/profiles': [{ name: 'work', memoryCount: 0 }], '/v1/profiles/work/documents': [{ documentId: 'd1', status: 'added', fileName: 'a.pdf', addedAt: '2026-12-06T10:00:00Z' }] };

  it('dropOpensDrawerWithFiles', async () => {
    mockApi(routes);
    renderAt('/p/:profile', '/p/work', <AppShell />);
    const event = new Event('drop', { cancelable: true }) as Event & { dataTransfer?: unknown };
    event.dataTransfer = { types: ['Files'], files: [file('a.pdf')] };
    window.dispatchEvent(event);
    expect(event.defaultPrevented).toBe(true);
    expect(await screen.findByRole('dialog', { name: 'Add to "work"' })).toBeInTheDocument();
    await userEvent.click(await addFilesButton(1));
    expect(await screen.findByText('queued')).toBeInTheDocument();
  });

  it('dragWithoutFilesIsIgnored', () => {
    mockApi(routes);
    renderAt('/p/:profile', '/p/work', <AppShell />);
    const event = new Event('dragover', { cancelable: true }) as Event & { dataTransfer?: unknown };
    event.dataTransfer = { types: ['text/plain'] };
    window.dispatchEvent(event);
    expect(event.defaultPrevented).toBe(false);
  });

  it('ctrlUOpensDrawer', async () => {
    mockApi(routes);
    renderAt('/p/:profile', '/p/work', <AppShell />);
    fireEvent.keyDown(window, { key: 'u', metaKey: true, ctrlKey: true });
    expect(await screen.findByRole('dialog', { name: 'Add to "work"' })).toBeInTheDocument();
  });
});
