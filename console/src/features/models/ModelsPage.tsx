import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, errorMessage } from '../../api/client';
import {
  createProvider, deleteProvider, getSlots, listProviderModels, listProviders, setSlot, testModel, updateProvider,
  SLOT_NAMES, type Assignment, type AssignmentBody, type ModelTestBody, type Provider, type ProviderBody, type SlotName,
  type SlotRole, type SlotView
} from '../../api/models';
import { qk } from '../../api/queries';
import { clock, duration, integer } from '../../lib/format';
import { Button, Segmented, Select, TextInput } from '../../ui/controls';
import { Card, CardHeader, EmptyInline, ErrorBanner, Page, PageHeader, PageIntro, Pill, SkeletonRows } from '../../ui/display';
import { Dialog, useToast } from '../../ui/overlay';
import styles from './models.module.css';

const SLOT_COPY: Record<SlotName, { label: string; hint: string }> = {
  small: { label: 'Small', hint: 'Structured stages: extraction, verification, classification, reranking' },
  big: { label: 'Big', hint: 'Writing: recall answers, wiki articles, cluster claims' },
  embedding: { label: 'Embedding', hint: 'Vectors for search; a fallback must serve the same model and width' }
};

const REEMBED_COPY = 'Changing the embedding model re-embeds every memory after the next restart.';

type Editing =
  | { kind: 'provider'; provider: Provider | null }
  | { kind: 'test'; provider: Provider }
  | { kind: 'member'; slot: SlotView; role: SlotRole };

export function ModelsPage() {
  const providers = useQuery({ queryKey: qk.modelProviders, queryFn: ({ signal }) => listProviders(signal) });
  const slots = useQuery({ queryKey: qk.modelSlots, queryFn: ({ signal }) => getSlots(signal), refetchInterval: 15_000 });
  const [editing, setEditing] = useState<Editing | null>(null);
  const close = () => setEditing(null);

  return (
    <Page>
      <PageHeader crumb="Daemon / Settings" title="Models"
        meta={(
          <PageIntro>
            Saved providers and the three model slots every profile uses. Each slot has a primary and an optional fallback;
            the slot moves to its fallback when the primary keeps failing on rate limits or outages, and every article,
            cluster and answer records the model that wrote it.
          </PageIntro>
        )}
        actions={<Button variant="primary" icon="plus" onClick={() => setEditing({ kind: 'provider', provider: null })}>Add provider</Button>} />

      <Card flush aria-labelledby="providers-h">
        <CardHeader id="providers-h" title="Providers" sub="API keys are write-only: the console never reads one back." />
        {providers.isPending && <SkeletonRows rows={2} />}
        {providers.isError && <ErrorBanner error={providers.error} />}
        {providers.data?.length === 0 && <EmptyInline title="No providers yet" detail="Add one to point the slots at it." />}
        {providers.data && providers.data.length > 0 && (
          <ProviderTable providers={providers.data}
            onEdit={p => setEditing({ kind: 'provider', provider: p })} onTest={p => setEditing({ kind: 'test', provider: p })} />
        )}
      </Card>

      <section aria-labelledby="slots-h" className={styles.slots}>
        <h2 id="slots-h" className={styles.sectionTitle}>Model slots</h2>
        {slots.isPending && <SkeletonRows rows={3} height={96} />}
        {slots.isError && <ErrorBanner error={slots.error} />}
        {slots.data && [...slots.data].sort((a, b) => SLOT_NAMES.indexOf(a.slot) - SLOT_NAMES.indexOf(b.slot)).map(slot => (
          <SlotCard key={slot.slot} slot={slot} onEdit={role => setEditing({ kind: 'member', slot, role })} />
        ))}
      </section>

      {editing?.kind === 'provider' && <ProviderDialog provider={editing.provider} onClose={close} />}
      {editing?.kind === 'test' && <TestDialog provider={editing.provider} slots={slots.data ?? []} onClose={close} />}
      {editing?.kind === 'member' && (
        <MemberDialog slot={editing.slot} role={editing.role} providers={providers.data ?? []} onClose={close} />
      )}
    </Page>
  );
}

function ProviderTable({ providers, onEdit, onTest }: { providers: Provider[]; onEdit: (p: Provider) => void; onTest: (p: Provider) => void }) {
  return (
    <div className={styles.tableWrap}>
      <table className={styles.table}>
        <thead>
          <tr>
            <th scope="col">Name</th><th scope="col">Dialect</th><th scope="col">Base URL</th><th scope="col">Key</th>
            <th scope="col">Limit</th><th scope="col">Used by</th><th scope="col"><span className="sr-only">Actions</span></th>
          </tr>
        </thead>
        <tbody>
          {providers.map(p => (
            <tr key={p.id}>
              <td className={styles.name}>{p.name}</td>
              <td>{p.dialect}</td>
              <td className={styles.url}>{p.baseUrl}</td>
              <td>
                {p.hasApiKey
                  ? <span aria-label="API key saved" title="API key saved" className={styles.keyOn}>●</span>
                  : <span aria-label="No API key" title="No API key" className={styles.keyOff}>—</span>}
              </td>
              <td className="mono">{integer(p.maxConcurrentCalls)}</td>
              <td className={styles.usedBy}>{p.usedBy.length ? p.usedBy.join(', ') : '—'}</td>
              <td>
                <span className={styles.rowActions}>
                  <Button size="sm" onClick={() => onEdit(p)}>Edit</Button>
                  <Button size="sm" onClick={() => onTest(p)}>Test</Button>
                </span>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function memberText(a: Assignment): string {
  return `${a.providerName} · ${a.model}${a.embeddingDimension ? ` (${a.embeddingDimension})` : ''}`;
}

function memberMeta(slot: SlotName, a: Assignment): string | null {
  const parts: string[] = [];
  if (slot !== 'embedding') {
    if (a.disabledEffort) parts.push(`effort off: ${a.disabledEffort}`);
    if (a.enabledEffort) parts.push(`effort on: ${a.enabledEffort}`);
  }
  if (a.inputPricePerMillion > 0 || a.outputPricePerMillion > 0) {
    parts.push(`$${a.inputPricePerMillion} in · $${a.outputPricePerMillion} out per 1M tokens`);
  }
  return parts.length ? parts.join(' · ') : null;
}

function SlotCard({ slot, onEdit }: { slot: SlotView; onEdit: (role: SlotRole) => void }) {
  const client = useQueryClient();
  const toast = useToast();
  const copy = SLOT_COPY[slot.slot] ?? { label: slot.slot, hint: '' };
  const onFallback = slot.serving === 'fallback';
  const clear = useMutation({
    mutationFn: () => setSlot(slot.slot, { clearFallback: true }),
    onSuccess: result => {
      client.invalidateQueries({ queryKey: ['models'] });
      client.invalidateQueries({ queryKey: qk.status });
      toast.show('Fallback removed', result.restartRequired ? 'Takes effect after the next restart.' : `${copy.label} now runs on its primary only.`);
    },
    onError: e => toast.show('Could not remove the fallback', errorMessage(e), 'error')
  });
  return (
    <Card aria-label={`${copy.label} slot`} className={styles.slot}>
      <div className={styles.slotHead}>
        <h3>{copy.label}</h3>
        <span className={styles.hint}>{copy.hint}</span>
      </div>
      <div className={styles.member}>
        <span className={styles.role}>primary</span>
        <span className={styles.memberBody}>
          <span className="mono">{memberText(slot.primary)}</span>
          {memberMeta(slot.slot, slot.primary) && <span className={styles.hint}>{memberMeta(slot.slot, slot.primary)}</span>}
          {slot.pendingPrimary && <span className={styles.pending}>pending restart: <span className="mono">{memberText(slot.pendingPrimary)}</span></span>}
        </span>
        <span className={styles.status}>{!onFallback && <Pill tone="ok" dot="var(--ready)">serving</Pill>}</span>
        <span className={styles.rowActions}>
          <Button size="sm" onClick={() => onEdit('primary')}>Edit primary</Button>
        </span>
      </div>
      <div className={styles.member}>
        <span className={styles.role}>fallback</span>
        <span className={styles.memberBody}>
          <span className="mono">{slot.fallback ? memberText(slot.fallback) : '—'}</span>
          {slot.fallback && memberMeta(slot.slot, slot.fallback) && <span className={styles.hint}>{memberMeta(slot.slot, slot.fallback)}</span>}
          {slot.pendingFallback && <span className={styles.pending}>pending restart: <span className="mono">{memberText(slot.pendingFallback)}</span></span>}
        </span>
        <span className={styles.status}>
          {onFallback && (
            <>
              <Pill tone="warn" dot="var(--accent)">
                on fallback{slot.since ? ` since ${clock(slot.since)}` : ''}{slot.lastSwitchReason ? ` (${slot.lastSwitchReason})` : ''}
              </Pill>
              {slot.cooldownUntil && <span className={styles.hint}>back to primary at {clock(slot.cooldownUntil)}</span>}
            </>
          )}
        </span>
        <span className={styles.rowActions}>
          <Button size="sm" onClick={() => onEdit('fallback')}>{slot.fallback ? 'Edit fallback' : 'Add fallback'}</Button>
          {slot.fallback && <Button size="sm" variant="ghost" disabled={clear.isPending} onClick={() => clear.mutate()}>Remove fallback</Button>}
        </span>
      </div>
    </Card>
  );
}

function providerConflict(error: unknown): string[] | null {
  if (!(error instanceof ApiError) || error.code !== 'provider_in_use') return null;
  const slots = (error.body as { slots?: unknown } | undefined)?.slots;
  return Array.isArray(slots) ? slots.map(String) : [];
}

function ProviderDialog({ provider, onClose }: { provider: Provider | null; onClose: () => void }) {
  const client = useQueryClient();
  const toast = useToast();
  const [name, setName] = useState(provider?.name ?? '');
  const [dialect, setDialect] = useState(provider?.dialect === 'azure' ? 'azure' : 'openai');
  const [baseUrl, setBaseUrl] = useState(provider?.baseUrl ?? '');
  const [apiKey, setApiKey] = useState('');
  const [apiVersion, setApiVersion] = useState(provider?.apiVersion ?? '');
  const [limit, setLimit] = useState(provider ? String(provider.maxConcurrentCalls) : '');
  const [deleting, setDeleting] = useState(false);

  const body = (): ProviderBody => ({
    name: name.trim(),
    dialect,
    baseUrl: baseUrl.trim(),
    apiKey: apiKey || null,
    apiVersion: dialect === 'azure' ? apiVersion.trim() || null : null,
    maxConcurrentCalls: limit.trim() ? Number(limit) : null
  });
  const refresh = () => {
    client.invalidateQueries({ queryKey: ['models'] });
    client.invalidateQueries({ queryKey: qk.status });
  };
  const save = useMutation({
    mutationFn: () => (provider ? updateProvider(provider.id, body()) : createProvider(body())),
    onSuccess: saved => { refresh(); toast.show(provider ? 'Provider saved' : 'Provider added', saved.name); onClose(); }
  });
  const remove = useMutation({
    mutationFn: () => deleteProvider(provider!.id),
    onSuccess: () => { refresh(); toast.show('Provider deleted', provider!.name); onClose(); }
  });
  const inUse = providerConflict(remove.error);
  const error = save.error ?? (inUse ? null : remove.error);
  const valid = name.trim() && baseUrl.trim() && (!limit.trim() || Number(limit) > 0);

  return (
    <Dialog title={provider ? 'Edit provider' : 'Add provider'} onClose={onClose}
      footer={<>
        {provider && !deleting && <Button variant="ghost" onClick={() => setDeleting(true)}>Delete provider</Button>}
        <span className={styles.grow} />
        <Button onClick={onClose}>Cancel</Button>
        <Button variant="primary" type="submit" form="provider-form" disabled={!valid || save.isPending}>Save</Button>
      </>}>
      <form id="provider-form" className={styles.form} onSubmit={event => { event.preventDefault(); if (valid) save.mutate(); }}>
        <label className={styles.field}>
          <span>Name</span>
          <TextInput mono value={name} autoFocus onChange={e => setName(e.target.value)} />
          <span className={styles.fieldHint}>Shown on every slot and on everything its models write.</span>
        </label>
        <div className={styles.field}>
          <span>Dialect</span>
          <Segmented label="Dialect" value={dialect} onChange={setDialect}
            options={[{ value: 'openai', label: 'OpenAI-compatible' }, { value: 'azure', label: 'Azure' }]} />
          <span className={styles.fieldHint}>
            {dialect === 'azure' ? 'Model names are Azure deployment names.' : 'Covers Ollama, LM Studio, llama.cpp, vLLM, OpenRouter and OpenAI.'}
          </span>
        </div>
        <label className={styles.field}>
          <span>Base URL</span>
          <TextInput mono type="url" value={baseUrl} onChange={e => setBaseUrl(e.target.value)} placeholder="http://127.0.0.1:11434" />
          <span className={styles.fieldHint}>Without /v1.</span>
        </label>
        <label className={styles.field}>
          <span>API key</span>
          <TextInput mono type="password" autoComplete="off" value={apiKey} onChange={e => setApiKey(e.target.value)}
            placeholder={provider?.hasApiKey ? 'Leave empty to keep the saved key' : ''} />
          <span className={styles.fieldHint}>
            {provider?.hasApiKey
              ? 'A key is saved. It is kept only while the base URL stays on the same host; a new URL needs the key again.'
              : 'Write-only: the console never reads it back. A local server usually needs none.'}
          </span>
        </label>
        {dialect === 'azure' && (
          <label className={styles.field}>
            <span>Azure API version</span>
            <TextInput mono value={apiVersion} onChange={e => setApiVersion(e.target.value)} placeholder="2024-10-21" />
          </label>
        )}
        <label className={styles.field}>
          <span>Concurrent calls</span>
          <TextInput mono type="number" min={1} value={limit} onChange={e => setLimit(e.target.value)} placeholder={provider ? '' : 'default'} />
          <span className={styles.fieldHint}>How many structured calls may run on this provider at once. A single-GPU server gains little past 4.</span>
        </label>
      </form>
      <ModelTester providerId={provider?.id ?? null} request={(slot, model) => ({ providerId: provider?.id ?? null, draft: body(), slot, model })}
        disabled={!valid} />
      {deleting && provider && (
        <div className={styles.confirm}>
          <span>Delete {provider.name}? Slots that use it must move to another provider first.</span>
          <span className={styles.grow} />
          <Button onClick={() => { setDeleting(false); remove.reset(); }}>Keep it</Button>
          <Button variant="danger" disabled={remove.isPending} onClick={() => remove.mutate()}>Delete {provider.name}</Button>
        </div>
      )}
      {inUse && (
        <ErrorBanner>
          {provider?.name} is still used by {inUse.join(', ')}. Point those slots at another provider first.
        </ErrorBanner>
      )}
      {error && <ErrorBanner error={error} />}
    </Dialog>
  );
}

function TestDialog({ provider, slots, onClose }: { provider: Provider; slots: SlotView[]; onClose: () => void }) {
  const used = slots.flatMap(s => [s.primary, s.fallback].filter((a): a is Assignment => a?.providerId === provider.id).map(a => ({ slot: s.slot, model: a.model })));
  return (
    <Dialog title={`Test ${provider.name}`} onClose={onClose} footer={<Button onClick={onClose}>Close</Button>}>
      <p className={styles.copy}>Sends one tiny call to the model, with the saved key. It spends a few tokens.</p>
      <ModelTester providerId={provider.id} initial={used[0]} request={(slot, model) => ({ providerId: provider.id, slot, model })} />
    </Dialog>
  );
}

interface TesterProps {
  providerId: string | null;
  request: (slot: SlotName, model: string) => ModelTestBody;
  initial?: { slot: SlotName; model: string };
  disabled?: boolean;
}

function ModelTester({ providerId, request, initial, disabled }: TesterProps) {
  const [slot, setSlotName] = useState<SlotName>(initial?.slot ?? 'small');
  const [model, setModel] = useState(initial?.model ?? '');
  const models = useProviderModels(providerId);
  const test = useMutation({ mutationFn: () => testModel(request(slot, model.trim())) });
  const result = test.data;
  return (
    <div className={styles.tester}>
      <span className={styles.testerLabel}>Try a model</span>
      <div className={styles.testerRow}>
        <Select aria-label="Slot to test" value={slot} onChange={e => { setSlotName(e.target.value as SlotName); test.reset(); }}>
          {SLOT_NAMES.map(s => <option key={s} value={s}>{SLOT_COPY[s].label}</option>)}
        </Select>
        <TextInput mono aria-label="Model to test" list="tester-models" value={model} placeholder="model name"
          onChange={e => { setModel(e.target.value); test.reset(); }} />
        <ModelOptions id="tester-models" models={models} />
        <Button disabled={disabled || !model.trim() || test.isPending} onClick={() => test.mutate()}>{test.isPending ? 'Testing…' : 'Test'}</Button>
      </div>
      {result && (
        <span role="status" className={result.reachable && result.dimensionMatches !== false ? styles.ok : styles.fail}>
          {result.reachable
            ? `ok · ${duration(result.latencyMs)}${result.embeddingDimensions ? ` · ${result.embeddingDimensions} dims${result.dimensionMatches === false ? ', not the running index width' : ''}` : ''}`
            : `${(result.errorKind ?? 'error').replace(/_/g, ' ')}${result.error ? `: ${result.error}` : ''}`}
        </span>
      )}
      {test.error && <span className={styles.fail}>{errorMessage(test.error)}</span>}
    </div>
  );
}

function useProviderModels(providerId: string | null): string[] {
  const models = useQuery({
    queryKey: qk.providerModels(providerId ?? ''),
    queryFn: ({ signal }) => listProviderModels(providerId!, signal),
    enabled: Boolean(providerId),
    retry: false,
    staleTime: 60_000
  });
  return models.data ?? [];
}

function ModelOptions({ id, models }: { id: string; models: string[] }) {
  return <datalist id={id}>{models.map(m => <option key={m} value={m} />)}</datalist>;
}

const priceText = (n: number | undefined) => (n === undefined ? '0' : String(n));

function MemberDialog({ slot, role, providers, onClose }: { slot: SlotView; role: SlotRole; providers: Provider[]; onClose: () => void }) {
  const client = useQueryClient();
  const toast = useToast();
  const copy = SLOT_COPY[slot.slot];
  const chat = slot.slot !== 'embedding';
  // Start from what the slot will run next: a pending embedding change wins over the running member.
  const base = role === 'primary' ? (slot.pendingPrimary ?? slot.primary) : (slot.pendingFallback ?? slot.fallback);
  const [providerId, setProviderId] = useState(base?.providerId ?? providers[0]?.id ?? '');
  // A new embedding fallback must serve the primary's model, so start from it.
  const [model, setModel] = useState(base?.model ?? (slot.slot === 'embedding' ? slot.primary.model : ''));
  const [disabledEffort, setDisabledEffort] = useState(base?.disabledEffort ?? 'none');
  const [enabledEffort, setEnabledEffort] = useState(base?.enabledEffort ?? '');
  const [inputPrice, setInputPrice] = useState(priceText(base?.inputPricePerMillion));
  const [outputPrice, setOutputPrice] = useState(priceText(base?.outputPricePerMillion));
  const [confirming, setConfirming] = useState(false);
  const models = useProviderModels(providerId || null);

  const member = (): AssignmentBody => ({
    providerId,
    model: model.trim(),
    // Every field is sent: a member is replaced in full, and anything left out reverts to its default.
    disabledEffort: chat ? disabledEffort.trim() || null : null,
    enabledEffort: chat ? enabledEffort.trim() || null : null,
    inputPricePerMillion: Number(inputPrice) || 0,
    outputPricePerMillion: Number(outputPrice) || 0
  });
  const save = useMutation({
    mutationFn: (acknowledgeReembed: boolean) => setSlot(slot.slot, { [role]: member(), ...(acknowledgeReembed ? { acknowledgeReembed } : {}) }),
    onSuccess: result => {
      client.invalidateQueries({ queryKey: ['models'] });
      client.invalidateQueries({ queryKey: qk.status });
      toast.show(result.restartRequired ? 'Saved for the next restart' : `${copy.label} ${role} saved`,
        result.restartRequired ? 'The daemon keeps the running model until it restarts.' : undefined);
      onClose();
    },
    onError: e => {
      if (e instanceof ApiError && e.code === 'reembed_required') setConfirming(true);
    }
  });
  const reembeds = slot.slot === 'embedding' && role === 'primary' && model.trim() !== slot.primary.model;
  const submit = () => {
    if (reembeds) setConfirming(true);
    else save.mutate(false);
  };
  const valid = providerId && model.trim() && Number(inputPrice) >= 0 && Number(outputPrice) >= 0;

  const cancelReembed = () => { setConfirming(false); save.reset(); };

  if (confirming) {
    return (
      <Dialog title="Re-embed every memory?" onClose={cancelReembed}
        footer={<>
          <Button onClick={cancelReembed}>Cancel</Button>
          <Button variant="danger" disabled={save.isPending} onClick={() => { setConfirming(false); save.mutate(true); }}>Re-embed after restart</Button>
        </>}>
        <p className={styles.copy}>{REEMBED_COPY}</p>
        <p className={styles.copy}>
          Until then the daemon keeps serving <span className="mono">{slot.primary.model}</span>; the new model,
          <span className="mono"> {model.trim()}</span>, is saved as pending.
        </p>
      </Dialog>
    );
  }

  return (
    <Dialog title={`${copy.label} ${role}`} onClose={onClose}
      footer={<>
        <Button onClick={onClose}>Cancel</Button>
        <Button variant="primary" type="submit" form="member-form" disabled={!valid || save.isPending}>Save</Button>
      </>}>
      <form id="member-form" className={styles.form} onSubmit={event => { event.preventDefault(); if (valid) submit(); }}>
        <label className={styles.field}>
          <span>Provider</span>
          <Select value={providerId} onChange={e => setProviderId(e.target.value)}>
            {!providerId && <option value="">Choose a provider</option>}
            {providers.map(p => <option key={p.id} value={p.id}>{p.name}</option>)}
          </Select>
        </label>
        <label className={styles.field}>
          <span>Model</span>
          <TextInput mono list="member-models" value={model} onChange={e => setModel(e.target.value)} />
          <ModelOptions id="member-models" models={models} />
          <span className={styles.fieldHint}>
            {slot.slot === 'embedding' && role === 'fallback'
              ? `Must be the same model and width as the primary (${slot.primary.model}), typically on another server.`
              : 'Pick one the provider reports, or type any name it serves.'}
          </span>
          {reembeds && <span className={styles.warn}>{REEMBED_COPY}</span>}
        </label>
        {chat && (
          <div className={styles.pair}>
            <label className={styles.field}>
              <span>Effort with reasoning off</span>
              <TextInput mono value={disabledEffort} onChange={e => setDisabledEffort(e.target.value)} />
              <span className={styles.fieldHint}>none suits Ollama; OpenAI reasoning models need minimal or low.</span>
            </label>
            <label className={styles.field}>
              <span>Effort with reasoning on</span>
              <TextInput mono value={enabledEffort} onChange={e => setEnabledEffort(e.target.value)} placeholder="provider default" />
            </label>
          </div>
        )}
        <div className={styles.pair}>
          <label className={styles.field}>
            <span>Input price</span>
            <TextInput mono type="number" min={0} step="any" value={inputPrice} onChange={e => setInputPrice(e.target.value)} />
            <span className={styles.fieldHint}>USD per million prompt tokens.</span>
          </label>
          <label className={styles.field}>
            <span>Output price</span>
            <TextInput mono type="number" min={0} step="any" value={outputPrice} onChange={e => setOutputPrice(e.target.value)} />
            <span className={styles.fieldHint}>USD per million completion tokens.</span>
          </label>
        </div>
      </form>
      {save.error && <ErrorBanner error={save.error} />}
    </Dialog>
  );
}
