import { fireEvent, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { mockApi, renderAt } from '../../test/render';
import { RecallPage } from './RecallPage';

afterEach(() => vi.restoreAllMocks());

it('uses the default for unknown modes and shows where evidence came from', async () => {
  const calls = mockApi({
    '/pieria-status': {},
    '/v1/profiles/p/recall': {
      answer: null,
      memories: [{
        id: 'raw-message:one', type: 'event', content: 'The source text',
        origin: { sourceId: 'engineering', harvester: 'jira', externalId: 'ENG-42',
          url: 'https://jira.example/browse/ENG-42', trust: 'untrusted' }
      }]
    }
  });
  renderAt('/p/:profile/recall', '/p/p/recall?mode=unknown&q=What+happened', <RecallPage />);

  fireEvent.click(screen.getByRole('button', { name: /ask/i }));

  expect(await screen.findByText('The source text')).toBeInTheDocument();
  expect(screen.getByText(/untrusted · jira · engineering/)).toBeInTheDocument();
  expect(screen.getByRole('link', { name: 'ENG-42' })).toHaveAttribute('href', 'https://jira.example/browse/ENG-42');
  expect(calls.find(call => call.url.pathname.endsWith('/recall'))?.init?.body).toContain('"mode":"synthesized"');
});

it('saysWhichModelWroteTheAnswer', async () => {
  mockApi({
    '/v1/profiles/p/recall': {
      answer: 'The daemon serves it.',
      memories: [{ id: 'm1', type: 'fact', content: 'The console is served by the daemon' }],
      answeredBy: { slot: 'big', role: 'fallback', provider: 'local-ollama', model: 'gemma4:12b-mlx' }
    }
  });
  renderAt('/p/:profile/recall', '/p/p/recall?q=Who+serves+the+console', <RecallPage />);

  fireEvent.click(screen.getByRole('button', { name: /ask/i }));

  expect(await screen.findByText('synthesized by local-ollama · gemma4:12b-mlx (fallback) from 1 memory')).toBeInTheDocument();
});

it('labels a derived recall result with its sources', async () => {
  mockApi({
    '/v1/profiles/p/recall': {
      answer: null,
      memories: [{
        id: 'c1', type: 'fact', content: 'A topic summary',
        derivedFrom: [{ sourceId: 'eng', harvester: 'jira', trust: 'untrusted' }, { sourceId: 'doc-1', harvester: null, trust: 'untrusted' }]
      }]
    }
  });
  renderAt('/p/:profile/recall', '/p/p/recall?q=topic', <RecallPage />);

  fireEvent.click(screen.getByRole('button', { name: /ask/i }));

  expect(await screen.findByText('derived from: untrusted · jira · eng, untrusted · doc-1')).toBeInTheDocument();
});

it('marks a memory whose support changed', async () => {
  const dependency = (state: string, label: string) => ({
    id: label, profile: 'p', memoryId: 'm1', revisionId: 'r1', memory: 'We retry twice', state, reason: 'changed', granularity: 'file',
    target: { ref: label, kind: 'code_file', label }, versionId: 'v1', observationId: 'o1', linkedAt: '2026-01-01T00:00:00Z'
  });
  mockApi({
    '/v1/profiles/p/recall': {
      answer: null,
      memories: [{ id: 'm1', type: 'fact', content: 'We retry twice' }, { id: 'm2', type: 'fact', content: 'We log failures' }],
      freshness: [dependency('source_missing', 'src/Retry.java')]
    }
  });
  renderAt('/p/:profile/recall', '/p/p/recall?q=retry', <RecallPage />);

  fireEvent.click(screen.getByRole('button', { name: /ask/i }));

  expect(await screen.findAllByText('source missing')).toHaveLength(1);
  expect(screen.getByText(/depends on src\/Retry\.java/)).toBeInTheDocument();
});
