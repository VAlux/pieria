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
