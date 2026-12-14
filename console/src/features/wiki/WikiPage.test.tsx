import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { WikiPage } from './WikiPage';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const state = { enabled: true, initialized: true, corpusWatermark: 10, projectionWatermark: 10, revision: 3 };
const fallbackWriter = { slot: 'big', role: 'fallback', provider: 'local-ollama', model: 'gemma4:12b-mlx' };

const card = {
  id: 'topic-1', title: 'Console', kind: 'topic', scope: null, parentId: 'dir-1', descriptorRevision: 2, evidenceCount: 2,
  generation: 'ready', freshness: 'current', generatedBy: fallbackWriter, excerpt: null
};

const member = (providerName: string, model: string) => ({
  providerId: providerName, providerName, model, disabledEffort: 'none', enabledEffort: null,
  inputPricePerMillion: 0, outputPricePerMillion: 0, embeddingDimension: null
});

function show() {
  const calls = mockApi({
    '/v1/profiles/p/wiki/status': {
      state, projectionLag: 0, unassignedEvidence: 0, pagesTotal: 1, articlesReady: 1, articlesAbsent: 0,
      articlesStale: 0, jobsQueued: 0, jobsGenerating: 0, jobsFailed: 0
    },
    '/v1/profiles/p/wiki': { state, pages: [], nextCursor: null },
    '/v1/profiles/p/wiki/pages/topic-1': {
      state, page: card, body: 'The console is served by the daemon.', versionId: 'v1', generatedBy: fallbackWriter,
      evidence: [], links: [], job: null, totalSources: 2, omittedSources: 0, addedSources: 0, removedSources: 0,
      renderingUpgrade: false
    },
    '/v1/profiles/p/wiki/pages/topic-1/evaluate': { status: 'queued', reason: null, job: null, versionId: null },
    '/v1/models/slots': {
      slots: [{
        slot: 'big', primary: member('remote-openai', 'gpt-x'), fallback: member('local-ollama', 'gemma4:12b-mlx'),
        pendingPrimary: null, pendingFallback: null, serving: 'primary', since: null, cooldownUntil: null, lastSwitchReason: null
      }]
    }
  });
  renderAt('/p/:profile/wiki/:pageId', '/p/p/wiki/topic-1', <WikiPage />);
  return calls;
}

describe('WikiPage', () => {
  it('wikiPageShowsGeneratedByAndRegenerateWithFallback', async () => {
    const calls = show();

    expect(await screen.findByText('Written by local-ollama · gemma4:12b-mlx (fallback)')).toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: 'Regenerate with…' }));
    await userEvent.click(await screen.findByRole('menuitem', { name: /Fallback/ }));

    await vi.waitFor(() => expect(calls.some(c => c.url.pathname.endsWith('/evaluate'))).toBe(true));
    const evaluate = calls.find(c => c.url.pathname.endsWith('/evaluate'))!;
    expect(JSON.parse(String(evaluate.init?.body))).toMatchObject({ use: 'fallback', intent: 'refresh', expectedVersionId: 'v1' });
  });

  it('filtersTheDirectoryByTheModelThatWroteIt', async () => {
    const calls = mockApi({
      '/v1/profiles/p/wiki/status': {
        state, projectionLag: 0, unassignedEvidence: 0, pagesTotal: 1, articlesReady: 1, articlesAbsent: 0,
        articlesStale: 0, jobsQueued: 0, jobsGenerating: 0, jobsFailed: 0
      },
      '/v1/profiles/p/wiki': (url: URL) => url.searchParams.get('parent')
        ? { state, pages: url.searchParams.get('generatedModel') === 'gemma4:12b-mlx' ? [card] : [], nextCursor: null }
        : { state, pages: [{ ...card, id: 'dir-1', title: 'Topics', kind: 'directory', parentId: null, generatedBy: null }], nextCursor: null },
      '/v1/models/slots': { slots: [] }
    });
    renderAt('/p/:profile/wiki', '/p/p/wiki', <WikiPage />);

    await userEvent.type(await screen.findByRole('combobox', { name: 'Written by' }), 'gemma4:12b-mlx');

    expect(await screen.findByRole('link', { name: /Console/ })).toBeInTheDocument();
    const child = calls.filter(c => c.url.searchParams.get('parent') === 'dir-1').at(-1)!;
    expect(child.url.searchParams.get('generatedModel')).toBe('gemma4:12b-mlx');
    const root = calls.filter(c => c.url.pathname === '/v1/profiles/p/wiki' && !c.url.searchParams.get('parent'));
    expect(root.every(c => !c.url.searchParams.has('generatedModel'))).toBe(true);
  });
});
