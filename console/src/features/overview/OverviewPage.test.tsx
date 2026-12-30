import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { OverviewPage } from './OverviewPage';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const stats = (spend: unknown) => ({
  name: 'empty', createdAt: '2026-01-01T00:00:00Z', totalActive: 0, byType: {}, superseded: 0, sessions: 0,
  firstMemoryAt: null, lastMemoryAt: null, vectorizationBacklog: 0,
  impact: { recalls: 0, tokensSaved: 0, tokensIngested: 0, tokensStored: 0, contextWindowTokens: 200_000, pricePerMillionTokens: 0 },
  spend
});

function show(spend: unknown) {
  mockApi({ '/v1/profiles/empty/stats': stats(spend) });
  renderAt('/p/:profile', '/p/empty', <OverviewPage />);
}

describe('OverviewPage', () => {
  it('rendersAProfileThatHasNeverCalledAModel', async () => {
    show(null);

    expect(await screen.findByText('Active memories')).toBeInTheDocument();
    expect(screen.getByText('Memory mix')).toBeInTheDocument();
    expect(screen.queryByText('Inference spend')).toBeNull();
  });

  it('showsSpendPerTierAndModelOnceTheProfileHasCalledAModel', async () => {
    show({
      tiers: [{
        tier: 'EXTRACTION', calls: 3, promptTokens: 1200, completionTokens: 300, costUsd: 0.5,
        models: [{ role: 'fallback', provider: 'local-ollama', model: 'qwen3.5:9b-mlx', calls: 3, promptTokens: 1200, completionTokens: 300, costUsd: 0.5 }]
      }],
      totalPromptTokens: 1200, totalCompletionTokens: 300, totalCostUsd: 0.5, costAvailable: true
    });

    expect(await screen.findByText('Inference spend')).toBeInTheDocument();
    expect(screen.getByRole('cell', { name: 'extraction' })).toBeInTheDocument();
    expect(screen.getByRole('cell', { name: 'local-ollama · qwen3.5:9b-mlx (fallback)' })).toBeInTheDocument();
    expect(screen.getAllByRole('cell', { name: '$0.50' })).toHaveLength(2);
  });

  it('listsUnresolvedConflictsUnderNeedsAttention', async () => {
    const side = (id: string, excerpt: string) => ({ memoryId: id, revisionId: id, type: 'fact', excerpt, origin: null, citation: null, validFrom: null, validTo: null });
    const conflict = {
      id: 'c1', profile: 'empty', state: 'open', left: side('m1', 'Ships in May'), right: side('m2', 'Ships in July'),
      version: { id: 'v1', action: 'open', author: 'person', reason: 'Two dates', explanation: null, recordedFrom: '2026-02-01T00:00:00Z', recordedTo: null }
    };
    mockApi({ '/v1/profiles/empty/stats': stats(null), '/v1/profiles/empty/conflicts': { conflicts: [conflict], nextCursor: null }, '/v1/profiles/empty/conflicts/c1': conflict });
    renderAt('/p/:profile', '/p/empty', <OverviewPage />);

    expect(await screen.findByText('1 unresolved conflict')).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole('button', { name: 'Compare' }));
    expect(await screen.findByText('Ships in July')).toBeInTheDocument();
  });

  it('listsSourceChangesThatWaitForADecision', async () => {
    const calls = mockApi({
      '/v1/profiles/empty/stats': stats(null),
      '/v1/profiles/empty/source-changes': { changes: [], nextCursor: null },
      '/v1/profiles/empty/source-changes/counts': [{ sourceId: 'jira', added: 0, changed: 0, disputed: 2, gone: 0, itemsDeleted: 0, pending: 2 }]
    });
    renderAt('/p/:profile', '/p/empty', <OverviewPage />);

    expect(await screen.findByText('2 source changes to decide')).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole('button', { name: 'Decide' }));
    expect(await screen.findByText('Nothing changed here.')).toBeInTheDocument();
    expect(calls.find(c => c.url.pathname.endsWith('/source-changes'))!.url.searchParams.get('pending')).toBe('true');
  });

  it('listsMemoriesWhoseSupportChanged', async () => {
    const dependency = {
      id: 'd1', profile: 'empty', memoryId: 'm1', revisionId: 'r1', memory: 'We retry twice', state: 'source_missing', reason: 'missing', granularity: 'file',
      target: { ref: 't1', kind: 'code_file', label: 'src/Retry.java' }, versionId: 'v1', observationId: 'o1', linkedAt: '2026-01-01T00:00:00Z', checkedAt: '2026-02-01T00:00:00Z'
    };
    mockApi({ '/v1/profiles/empty/stats': stats(null), '/v1/profiles/empty/freshness': { dependencies: [dependency], nextCursor: null } });
    renderAt('/p/:profile', '/p/empty', <OverviewPage />);

    expect(await screen.findByText('1 dependency to review')).toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole('button', { name: 'Review' }));
    expect(await screen.findByRole('article', { name: 'File: src/Retry.java' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Still true' })).toBeNull();
  });
});
