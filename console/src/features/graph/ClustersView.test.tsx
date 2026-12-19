import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ClustersView } from './ClustersView';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const cluster = {
  id: 'c1', profileId: 'p', revision: 4, title: 'Console serving', scope: null, state: 'active',
  directCount: 2, distinctOriginalCount: 2, freshness: 'current'
};

const member = (providerName: string, model: string) => ({
  providerId: providerName, providerName, model, disabledEffort: 'none', enabledEffort: null,
  inputPricePerMillion: 0, outputPricePerMillion: 0, embeddingDimension: null
});

describe('ClustersView', () => {
  it('showsWhoWroteTheClaimsAndRegeneratesWithTheFallback', async () => {
    const calls = mockApi({
      '/v1/profiles/p/clusters': [cluster],
      '/v1/profiles/p/clusters/c1/synthesis': {
        id: 's1', clusterId: 'c1', structureRevision: 4, body: null, status: 'published', claims: [],
        generatedBy: { slot: 'big', role: 'primary', provider: 'remote-openai', model: 'gpt-x' }
      },
      '/v1/profiles/p/clusters/c1/originals': [],
      '/v1/profiles/p/clusters/c1/regenerate': { id: 'run-1', state: 'queued' },
      '/v1/profiles/p/clustering/runs': [],
      '/v1/models/slots': {
        slots: [{
          slot: 'big', primary: member('remote-openai', 'gpt-x'), fallback: member('local-ollama', 'gemma4:12b-mlx'),
          pendingPrimary: null, pendingFallback: null, serving: 'primary', since: null, cooldownUntil: null, lastSwitchReason: null
        }]
      }
    });
    renderAt('/p/:profile/graph', '/p/p/graph?view=clusters',
      <ClustersView profile="p" inspector onCloseInspector={() => undefined} onOpenInspector={() => undefined} leftInset={0} />);

    expect(await screen.findByText('Written by remote-openai · gpt-x')).toBeInTheDocument();

    await userEvent.click(screen.getByRole('button', { name: 'Regenerate with…' }));
    await userEvent.click(await screen.findByRole('menuitem', { name: /Fallback/ }));

    await vi.waitFor(() => expect(calls.some(c => c.url.pathname.endsWith('/regenerate'))).toBe(true));
    const regenerate = calls.find(c => c.url.pathname.endsWith('/regenerate'))!;
    expect(JSON.parse(String(regenerate.init?.body))).toEqual({ expectedRevision: 4, use: 'fallback' });
  });

  it('labelsASynthesisDerivedFromOutsideSourcesAndItsOutsideOriginals', async () => {
    mockApi({
      '/v1/profiles/p/clusters': [cluster],
      '/v1/profiles/p/clusters/c1/synthesis': {
        id: 's1', clusterId: 'c1', structureRevision: 4, body: 'Tickets close fast.', status: 'published',
        claims: [{ text: 'Tickets close fast.', supports: [], covers: [] }], generatedBy: null,
        derivedFrom: [{ sourceId: 'jira-a', harvester: 'jira', trust: 'untrusted' }]
      },
      '/v1/profiles/p/clusters/c1/originals': [
        { memoryId: 'm1', assertionRevisionId: 'r1', content: 'Ticket ACME-1 closed', sessionId: 's',
          origin: { sourceId: 'jira-a', harvester: 'jira', externalId: 'ACME-1', url: null, trust: 'untrusted' } },
        { memoryId: 'm2', assertionRevisionId: 'r2', content: 'My own note', sessionId: 's', origin: null }
      ],
      '/v1/profiles/p/clustering/runs': [],
      '/v1/models/slots': { slots: [] }
    });
    renderAt('/p/:profile/graph', '/p/p/graph?view=clusters',
      <ClustersView profile="p" inspector onCloseInspector={() => undefined} onOpenInspector={() => undefined} leftInset={0} />);

    expect(await screen.findByText('derived from: untrusted · jira · jira-a')).toBeInTheDocument();
    expect(await screen.findByText('untrusted · jira · ACME-1')).toBeInTheDocument();
    expect(screen.getAllByText(/untrusted · jira/)).toHaveLength(2);
  });

  it('showsNoOutsideLabelForAnOwnOnlyCluster', async () => {
    mockApi({
      '/v1/profiles/p/clusters': [cluster],
      '/v1/profiles/p/clusters/c1/synthesis': {
        id: 's1', clusterId: 'c1', structureRevision: 4, body: 'Own facts.', status: 'published',
        claims: [{ text: 'Own facts.', supports: [], covers: [] }], generatedBy: null
      },
      '/v1/profiles/p/clusters/c1/originals': [
        { memoryId: 'm2', assertionRevisionId: 'r2', content: 'My own note', sessionId: 's', origin: null }
      ],
      '/v1/profiles/p/clustering/runs': [],
      '/v1/models/slots': { slots: [] }
    });
    renderAt('/p/:profile/graph', '/p/p/graph?view=clusters',
      <ClustersView profile="p" inspector onCloseInspector={() => undefined} onOpenInspector={() => undefined} leftInset={0} />);

    expect(await screen.findByText('My own note')).toBeInTheDocument();
    expect(screen.queryByText(/derived from/)).not.toBeInTheDocument();
    expect(screen.queryByText(/untrusted/)).not.toBeInTheDocument();
  });

  it('filtersClustersByTheModelThatWroteThem', async () => {
    const calls = mockApi({
      '/v1/profiles/p/clusters': (url: URL) => (url.searchParams.get('generatedModel') ? [] : [cluster]),
      '/v1/profiles/p/clusters/c1/synthesis': null,
      '/v1/profiles/p/clusters/c1/originals': [],
      '/v1/profiles/p/clustering/runs': [],
      '/v1/models/slots': { slots: [] }
    });
    renderAt('/p/:profile/graph', '/p/p/graph?view=clusters',
      <ClustersView profile="p" inspector={false} onCloseInspector={() => undefined} onOpenInspector={() => undefined} leftInset={0} />);

    await userEvent.type(await screen.findByRole('combobox', { name: 'Written by' }), 'qwen3.5:9b-mlx');

    expect(await screen.findByText('No cluster claims written by qwen3.5:9b-mlx')).toBeInTheDocument();
    expect(calls.some(c => c.url.searchParams.get('generatedModel') === 'qwen3.5:9b-mlx')).toBe(true);
  });

  it('theWrittenByInputKeepsFocusWhileTheFilteredListLoads', async () => {
    const calls = mockApi({
      '/v1/profiles/p/clusters': (url: URL) => (url.searchParams.get('generatedModel') ? [] : [cluster]),
      '/v1/profiles/p/clusters/c1/synthesis': null,
      '/v1/profiles/p/clusters/c1/originals': [],
      '/v1/profiles/p/clustering/runs': [],
      '/v1/models/slots': { slots: [] }
    });
    renderAt('/p/:profile/graph', '/p/p/graph?view=clusters',
      <ClustersView profile="p" inspector={false} onCloseInspector={() => undefined} onOpenInspector={() => undefined} leftInset={0} />);

    const input = await screen.findByRole('combobox', { name: 'Written by' });
    await userEvent.type(input, 'qwen');
    await vi.waitFor(() => expect(calls.some(c => c.url.searchParams.get('generatedModel') === 'qwen')).toBe(true));
    expect(await screen.findByText('No cluster claims written by qwen')).toBeInTheDocument();

    expect(input.isConnected).toBe(true);
    expect(input).toHaveFocus();
    expect(input).toHaveValue('qwen');
    expect(screen.getAllByRole('combobox', { name: 'Written by' })).toEqual([input]);
  });
});
