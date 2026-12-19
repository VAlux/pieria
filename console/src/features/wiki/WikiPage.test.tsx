import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { WikiPage } from './WikiPage';
import { mockApi, renderAt, reply } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const card = (id: string, title: string, article: string, kind = 'entity') => ({ id, title, kind, support: 6, article, generatedBy: null });
const home = card('home', 'Home', 'current', 'home');
const storage = card('s1', 'Storage', 'current');
const console_ = card('s2', 'Console', 'stale', 'cluster');
const fresh = card('s3', 'Gateway', 'absent', 'code');

const overview = {
  enabled: true, home, outlineSource: 'model',
  sections: [{ title: 'Platform', pages: [storage, console_], sections: [{ title: 'Edges', pages: [fresh], sections: [] }] }]
};
const status = {
  enabled: true, resolvedAt: '2026-12-01T00:00:00Z', subjects: 5, pages: 4, glossary: 1, current: 2, stale: 1, absent: 1,
  outlineSource: 'model', writing: []
};

const cite = { ref: 'E1', memoryId: 'm1', excerpt: 'The daemon owns the store', type: 'fact', origin: 'direct', validity: [] };
const outside = (sourceId: string, externalId: string, url: string | null = null) => ({ sourceId, harvester: 'jira', externalId, url, trust: 'untrusted' });
const page = (c: ReturnType<typeof card>, over: object = {}) => ({
  card: c, state: 'page', aliases: ['DB'], body: 'Intro text.[^E1]\n\n- one\n- two\n\n```\ncode here\n```\n\nSee [Console](wiki:s2).',
  writtenAt: '2026-12-01T00:00:00Z', citations: [cite], parent: null, glossary: [], related: [console_], outsideSources: [], ...over
});

const base = (extra: Record<string, unknown> = {}) => ({
  '/v1/profiles/p/wiki': overview,
  '/v1/profiles/p/wiki/status': status,
  '/v1/models/slots': { slots: [] },
  ...extra
});

const show = (routes: Record<string, unknown>, url = '/p/p/wiki/s1') => {
  const calls = mockApi(base(routes));
  renderAt('/p/:profile/wiki/:pageId?', url, <WikiPage />);
  return calls;
};

describe('WikiPage', () => {
  it('opens the curation list from "Why these topics?"', async () => {
    show({
      '/v1/profiles/p/wiki/pages/s1': page(storage),
      '/v1/profiles/p/wiki/curation': { entries: [{ id: 'k', title: 'Kafka', name: 'Kafka', prior: 1, support: 5, places: 2, share: 0.5, action: 'topic',
        decidedTitle: null, intoId: null, intoTitle: null, reason: 'central', decidedAt: null, waiting: false, state: 'page',
        parentId: null, parentTitle: null }] }
    });
    await userEvent.click(await screen.findByRole('button', { name: 'Why these topics?' }));
    expect(await screen.findByText('central')).toBeInTheDocument();
  });

  it('shows "Uses 2 outside sources" and badges outside citations', async () => {
    const a = outside('eng', 'ENG-1', 'https://jira.example/ENG-1');
    const b = outside('ops', 'OPS-2');
    const cited = { ...cite, ref: 'E2', memoryId: 'm2', excerpt: 'Ticket says so', source: a };
    show({ '/v1/profiles/p/wiki/pages/s1': page(storage, { outsideSources: [a, b], citations: [cite, cited], body: 'One.[^E1] Two.[^E2]' }) });
    const line = await screen.findByText('Uses 2 outside sources');
    expect(line).toHaveAttribute('title', 'untrusted · jira · ENG-1 · https://jira.example/ENG-1\nuntrusted · jira · OPS-2');
    const badge = screen.getByText('jira');
    expect(badge).toHaveAttribute('title', 'untrusted · jira · ENG-1 · https://jira.example/ENG-1');
    expect(screen.getByRole('link', { name: '2' }).getAttribute('title')).toContain('untrusted · jira · ENG-1');
    expect(screen.getByRole('link', { name: '1' }).getAttribute('title')).toBe('The daemon owns the store');
  });

  it('says "1 outside source" for one', async () => {
    show({ '/v1/profiles/p/wiki/pages/s1': page(storage, { outsideSources: [outside('eng', 'ENG-1')] }) });
    expect(await screen.findByText('Uses 1 outside source')).toBeInTheDocument();
  });

  it('shows nothing about outside sources for an own-only article', async () => {
    show({ '/v1/profiles/p/wiki/pages/s1': page(storage) });
    await screen.findByRole('heading', { name: 'Storage' });
    expect(screen.queryByText(/outside source/)).toBeNull();
  });

  it('lists outline sections with Home first and article-state dots', async () => {
    show({ '/v1/profiles/p/wiki/pages/s1': page(storage) });
    const nav = await screen.findByRole('navigation', { name: 'Wiki pages' });
    const links = await within(nav).findAllByRole('link');
    expect(links.map(l => l.textContent)).toEqual(['Home', 'Storage', 'Console', 'Gateway']);
    expect(within(nav).getByLabelText('Console: out of date')).toBeInTheDocument();
    expect(within(nav).getByLabelText('Gateway: not written')).toBeInTheDocument();
    expect(within(nav).getByRole('button', { name: /Platform/ })).toHaveAttribute('aria-expanded', 'true');
  });

  it('opens a page, renders Markdown with lists, code and footnote superscripts whose title is the excerpt', async () => {
    show({ '/v1/profiles/p/wiki/pages/s1': page(storage) });
    expect(await screen.findByRole('heading', { name: 'Storage' })).toBeInTheDocument();
    expect(await screen.findByText('one')).toBeInTheDocument();
    expect(screen.getByText('code here')).toBeInTheDocument();
    const sup = screen.getByTitle('The daemon owns the store');
    expect(sup.tagName).toBe('A');
    expect(sup.closest('sup')).not.toBeNull();
    expect(screen.getByRole('complementary', { name: 'Sources' })).toHaveTextContent('The daemon owns the store');
  });

  it('starts a write when an absent page is opened, once per mount, and shows writing state', async () => {
    const calls = show({
      '/v1/profiles/p/wiki/pages/s3': page(fresh, { body: null, citations: [] }),
      '/v1/profiles/p/wiki/pages/s3/write': { taskId: 't1', alreadyRunning: false },
      '/v1/tasks/t1': { status: 'RUNNING', result: null, errorKind: null, errorMessage: null }
    }, '/p/p/wiki/s3');
    expect(await screen.findByText('Writing…')).toBeInTheDocument();
    await vi.waitFor(() => expect(calls.filter(c => c.url.pathname.endsWith('/s3/write'))).toHaveLength(1));
    await new Promise(r => setTimeout(r, 50));
    expect(calls.filter(c => c.url.pathname.endsWith('/s3/write'))).toHaveLength(1);
  });

  it('never writes a hidden subject when it is opened, and offers no Write button', async () => {
    const hidden = card('h1', 'Odesa', 'absent');
    const calls = show({ '/v1/profiles/p/wiki/pages/h1': page(hidden, { state: 'hidden', body: null, citations: [] }) }, '/p/p/wiki/h1');
    expect(await screen.findByRole('heading', { name: 'Odesa' })).toBeInTheDocument();
    expect(await screen.findByText(/too few memories/i)).toBeInTheDocument();
    await new Promise(r => setTimeout(r, 50));
    expect(calls.filter(c => c.url.pathname.endsWith('/write'))).toHaveLength(0);
    expect(screen.queryByRole('button', { name: 'Write article' })).toBeNull();
  });

  it('never writes Home before there is an outline', async () => {
    const calls = show({
      '/v1/profiles/p/wiki': { ...overview, sections: [], outlineSource: null, home: { ...home, article: 'absent', support: 0 } },
      '/v1/profiles/p/wiki/pages/home': page({ ...home, article: 'absent', support: 0 }, { body: null, citations: [], aliases: [] })
    }, '/p/p/wiki');
    expect(await screen.findByRole('heading', { name: 'Home' })).toBeInTheDocument();
    await new Promise(r => setTimeout(r, 50));
    expect(calls.filter(c => c.url.pathname.endsWith('/write'))).toHaveLength(0);
  });

  it('Rewrite posts a write and polls the task until done, then refetches the page', async () => {
    const calls = show({
      '/v1/profiles/p/wiki/pages/s2': page(console_),
      '/v1/profiles/p/wiki/pages/s2/write': { taskId: 't2', alreadyRunning: false },
      '/v1/tasks/t2': { status: 'SUCCEEDED', result: null, errorKind: null, errorMessage: null }
    }, '/p/p/wiki/s2');
    expect(await screen.findByText('out of date')).toBeInTheDocument();
    const pageGets = () => calls.filter(c => c.url.pathname === '/v1/profiles/p/wiki/pages/s2').length;
    const before = pageGets();
    await userEvent.click(await screen.findByRole('button', { name: 'Rewrite' }));
    await vi.waitFor(() => expect(calls.some(c => c.url.pathname === '/v1/tasks/t2')).toBe(true));
    await vi.waitFor(() => expect(pageGets()).toBeGreaterThan(before));
    const write = calls.find(c => c.url.pathname.endsWith('/s2/write'))!;
    expect(write.init?.method).toBe('POST');
  });

  it('stops polling a task that cannot be read', async () => {
    const calls = show({
      '/v1/profiles/p/wiki/pages/s2': page(console_),
      '/v1/profiles/p/wiki/pages/s2/write': { taskId: 't3', alreadyRunning: false },
      '/v1/tasks/t3': reply(404, { error: 'not_found' })
    }, '/p/p/wiki/s2');
    await userEvent.click(await screen.findByRole('button', { name: 'Rewrite' }));
    await vi.waitFor(() => expect(calls.filter(c => c.url.pathname === '/v1/tasks/t3').length).toBe(1));
    await new Promise(r => setTimeout(r, 2500));
    expect(calls.filter(c => c.url.pathname === '/v1/tasks/t3')).toHaveLength(1);
    await vi.waitFor(() => expect(screen.getByRole('button', { name: 'Rewrite' })).toBeEnabled());
  });

  it('glossary entries are listed on their page and a glossary subject opens its parent', async () => {
    const entry = card('g1', 'WAL', 'absent');
    show({
      '/v1/profiles/p/wiki/pages/s1': page(storage, { glossary: [entry] }),
      '/v1/profiles/p/wiki/pages/g1': page(entry, { body: null, citations: [], parent: storage })
    }, '/p/p/wiki/g1');
    expect(await screen.findByRole('heading', { name: 'Storage' })).toBeInTheDocument();
    expect(screen.getByTestId('location').textContent).toMatch(/^\/p\/p\/wiki\/s1/);
    expect(await screen.findByText('WAL')).toBeInTheDocument();
  });

  it('banner shows pages/current/stale counts and Build wiki posts /build', async () => {
    const calls = show({
      '/v1/profiles/p/wiki/pages/s1': page(storage),
      '/v1/profiles/p/wiki/build': { taskId: 'b1', alreadyRunning: false }
    });
    const banner = await screen.findByRole('region', { name: 'Wiki status' });
    await vi.waitFor(() => expect(banner).toHaveTextContent('4 pages · 2 current · 1 stale'));
    await userEvent.click(within(banner).getByRole('button', { name: 'Build wiki' }));
    await vi.waitFor(() => expect(calls.some(c => c.url.pathname.endsWith('/wiki/build') && c.init?.method === 'POST')).toBe(true));
  });

  it('search shows matching subjects and navigates on select', async () => {
    show({
      '/v1/profiles/p/wiki/pages/s1': page(storage),
      '/v1/profiles/p/wiki/pages/s2': page(console_),
      '/v1/profiles/p/wiki/search': [console_]
    });
    await userEvent.type(await screen.findByRole('searchbox', { name: 'Search the wiki' }), 'cons');
    await userEvent.click(await screen.findByRole('button', { name: /Console/ }));
    await vi.waitFor(() => expect(screen.getByTestId('location').textContent).toBe('/p/p/wiki/s2'));
  });

  it('says the wiki is off and offers no Build button when disabled', async () => {
    mockApi({ '/v1/profiles/p/wiki': { enabled: false, home, sections: [], outlineSource: null }, '/v1/profiles/p/wiki/status': { ...status, enabled: false } });
    renderAt('/p/:profile/wiki/:pageId?', '/p/p/wiki', <WikiPage />);
    expect(await screen.findByText(/wiki is off/i)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Build wiki' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Why these topics?' })).toBeNull();
  });

  it('offers "Why these topics?" only once the overview says the wiki is on', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(() => new Promise<Response>(() => {}));
    renderAt('/p/:profile/wiki/:pageId?', '/p/p/wiki', <WikiPage />);
    await vi.waitFor(() => expect(globalThis.fetch).toHaveBeenCalled());
    expect(screen.queryByRole('button', { name: 'Why these topics?' })).toBeNull();
  });
});
