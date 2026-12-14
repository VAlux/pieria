import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ModelsPage } from './ModelsPage';
import { mockApi, renderAt, reply } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const SECRET = 'sk-live-must-never-render';

const ollama = {
  id: 'p1', name: 'local-ollama', dialect: 'openai', baseUrl: 'http://127.0.0.1:11434', hasApiKey: false,
  apiVersion: null, maxConcurrentCalls: 4, usedBy: ['small fallback', 'big fallback', 'embedding primary']
};
// A daemon must never send a key; the mock does, to prove the page never renders one.
const openai = {
  id: 'p2', name: 'remote-openai', dialect: 'openai', baseUrl: 'https://api.openai.com', hasApiKey: true,
  apiVersion: null, maxConcurrentCalls: 24, usedBy: ['small primary', 'big primary'], apiKey: SECRET
};

const member = (providerId: string, providerName: string, model: string, extra: Record<string, unknown> = {}) => ({
  providerId, providerName, model, disabledEffort: 'none', enabledEffort: null,
  inputPricePerMillion: 0, outputPricePerMillion: 0, embeddingDimension: null, ...extra
});

const slot = (name: string, primary: unknown, fallback: unknown, extra: Record<string, unknown> = {}) => ({
  slot: name, primary, fallback, pendingPrimary: null, pendingFallback: null, serving: 'primary',
  since: null, cooldownUntil: null, lastSwitchReason: null, ...extra
});

function slots() {
  return {
    slots: [
      slot('small', member('p2', 'remote-openai', 'gpt-x-mini'), member('p1', 'local-ollama', 'qwen3.5:9b-mlx')),
      slot('big', member('p2', 'remote-openai', 'gpt-x'), member('p1', 'local-ollama', 'gemma4:12b-mlx'), {
        serving: 'fallback', since: new Date(Date.now() - 60_000).toISOString(),
        cooldownUntil: new Date(Date.now() + 5 * 60_000).toISOString(), lastSwitchReason: 'rate limited (429)'
      }),
      slot('embedding', member('p1', 'local-ollama', 'mxbai-embed-large', { embeddingDimension: 1024 }), null)
    ]
  };
}

function show(extra: Record<string, unknown> = {}) {
  const calls = mockApi({
    '/v1/models/providers': [openai, ollama],
    '/v1/models/slots': slots(),
    '/v1/models/providers/p1/models': ['mxbai-embed-large', 'nomic-embed-text'],
    '/v1/models/providers/p2/models': ['gpt-x', 'gpt-x-mini'],
    ...extra
  });
  renderAt('/p/:profile/models', '/p/p/models', <ModelsPage />);
  return calls;
}

describe('ModelsPage', () => {
  it('showsProvidersWithoutKeys', async () => {
    show();

    expect(await screen.findByText('https://api.openai.com')).toBeInTheDocument();
    const remote = screen.getByRole('row', { name: /remote-openai/ });
    expect(within(remote).getByLabelText('API key saved')).toBeInTheDocument();
    expect(within(screen.getByRole('row', { name: /local-ollama/ })).getByLabelText('No API key')).toBeInTheDocument();
    expect(document.body.innerHTML).not.toContain(SECRET);

    await userEvent.click(within(remote).getByRole('button', { name: 'Edit' }));

    const dialog = await screen.findByRole('dialog', { name: 'Edit provider' });
    expect(within(dialog).getByLabelText(/API key/)).toHaveValue('');
    expect(document.body.innerHTML).not.toContain(SECRET);
  });

  it('slotCardShowsFallbackBadge', async () => {
    show();

    const big = await screen.findByRole('region', { name: 'Big slot' });
    expect(within(big).getByText(/on fallback since \d\d:\d\d/)).toBeInTheDocument();
    expect(within(big).getByText(/back to primary at \d\d:\d\d/)).toBeInTheDocument();
    expect(within(big).getByText(/rate limited \(429\)/)).toBeInTheDocument();
    const small = screen.getByRole('region', { name: 'Small slot' });
    expect(within(small).queryByText(/on fallback since/)).toBeNull();
    expect(within(small).getByText('serving')).toBeInTheDocument();
  });

  it('embeddingChangeAsksToAcknowledge', async () => {
    const calls = show({
      '/v1/models/slots/embedding': () => ({
        slot: slot('embedding', member('p1', 'local-ollama', 'mxbai-embed-large', { embeddingDimension: 1024 }), null),
        restartRequired: true
      })
    });

    const embedding = await screen.findByRole('region', { name: 'Embedding slot' });
    await userEvent.click(within(embedding).getByRole('button', { name: 'Edit primary' }));
    const dialog = await screen.findByRole('dialog', { name: 'Embedding primary' });
    const model = within(dialog).getByLabelText(/^Model/);
    await userEvent.clear(model);
    await userEvent.type(model, 'nomic-embed-text');
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }));

    const confirm = await screen.findByRole('dialog', { name: 'Re-embed every memory?' });
    expect(within(confirm).getByText('Changing the embedding model re-embeds every memory after the next restart.')).toBeInTheDocument();
    expect(calls.some(c => c.init?.method === 'PUT')).toBe(false);

    await userEvent.click(within(confirm).getByRole('button', { name: 'Re-embed after restart' }));

    await vi.waitFor(() => expect(calls.some(c => c.init?.method === 'PUT')).toBe(true));
    const put = calls.find(c => c.init?.method === 'PUT')!;
    expect(put.url.pathname).toBe('/v1/models/slots/embedding');
    const body = JSON.parse(String(put.init?.body));
    expect(body.acknowledgeReembed).toBe(true);
    expect(body.primary).toMatchObject({ providerId: 'p1', model: 'nomic-embed-text' });
  });

  it('deleteInUseShowsSlots', async () => {
    show({
      '/v1/models/providers/p2': (_url: URL, init?: RequestInit) => init?.method === 'DELETE'
        ? reply(409, { code: 'provider_in_use', message: 'provider remote-openai is in use', slots: ['small primary', 'big primary'] })
        : openai
    });

    const remote = await screen.findByRole('row', { name: /remote-openai/ });
    await userEvent.click(within(remote).getByRole('button', { name: 'Edit' }));
    const dialog = await screen.findByRole('dialog', { name: 'Edit provider' });
    await userEvent.click(within(dialog).getByRole('button', { name: 'Delete provider' }));
    await userEvent.click(within(dialog).getByRole('button', { name: 'Delete remote-openai' }));

    const alert = await within(dialog).findByRole('alert');
    expect(alert).toHaveTextContent('small primary');
    expect(alert).toHaveTextContent('big primary');
  });

  it('reembedRequiredFromTheDaemonOpensTheConfirmDialog', async () => {
    // A provider-only change keeps the model name; the daemon's probe finds another width and asks.
    const calls = show({
      '/v1/models/slots/embedding': (_url: URL, init?: RequestInit) => (JSON.parse(String(init?.body)).acknowledgeReembed
        ? { slot: slot('embedding', member('p1', 'local-ollama', 'mxbai-embed-large', { embeddingDimension: 1024 }), null), restartRequired: true }
        : reply(400, { code: 'reembed_required', message: 'changing the embedding model re-embeds every memory; acknowledge to continue' }))
    });

    const embedding = await screen.findByRole('region', { name: 'Embedding slot' });
    await userEvent.click(within(embedding).getByRole('button', { name: 'Edit primary' }));
    const dialog = await screen.findByRole('dialog', { name: 'Embedding primary' });
    await userEvent.selectOptions(within(dialog).getByLabelText(/^Provider/), 'p2');
    await userEvent.click(within(dialog).getByRole('button', { name: 'Save' }));

    const confirm = await screen.findByRole('dialog', { name: 'Re-embed every memory?' });
    expect(calls.filter(c => c.init?.method === 'PUT')).toHaveLength(1);
    await userEvent.click(within(confirm).getByRole('button', { name: 'Cancel' }));

    const form = await screen.findByRole('dialog', { name: 'Embedding primary' });
    expect(within(form).queryByRole('alert')).toBeNull();
  });
});
