import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router';
import { ApiError, errorMessage } from '../../api/client';
import {
  attachDependency, dependencyTargets, listFreshness, memoryDependencies, reviewDependency,
  type Dependency, type DependencyTarget, type FreshnessState
} from '../../api/freshness';
import { qk } from '../../api/queries';
import type { Memory } from '../../api/types';
import { dayTime } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button, IconButton, SearchField } from '../../ui/controls';
import { EmptyInline, ErrorBanner, Pill, SectionLabel, Skeleton } from '../../ui/display';
import { Dialog, Drawer, useToast } from '../../ui/overlay';
import styles from './freshness.module.css';

const KIND: Record<DependencyTarget['kind'], string> = {
  code_file: 'File', code_symbol: 'Code', harvest_item: 'Source item', document_part: 'Document', assertion: 'Memory'
};
const STATE: Record<FreshnessState, { label: string; tone: 'ok' | 'warn' | 'neutral' }> = {
  needs_review: { label: 'needs review', tone: 'warn' },
  source_missing: { label: 'source missing', tone: 'warn' },
  unknown: { label: 'unknown', tone: 'neutral' },
  current: { label: 'current', tone: 'ok' }
};
const REASON: Record<Dependency['reason'], string> = {
  changed: 'It changed since you last accepted it.',
  moved: 'It seems to have moved.',
  not_found: 'It is no longer in its file.',
  ambiguous: 'It can no longer be told apart from similar content.',
  revised: 'It was corrected.',
  validity_changed: 'It now holds for a different time.',
  no_longer_holds: 'It no longer holds.',
  missing: 'It is gone from its source.',
  unreadable: 'The last scan could not read it.',
  not_observed: 'It has not been observed.',
  history: 'It cannot be checked for a past date.',
  unchanged: 'Unchanged since you accepted it.'
};
/** What a person can accept as it is now: anything that still has content. */
const ACCEPTABLE = new Set<Dependency['reason']>(['changed', 'revised', 'validity_changed']);

/** Says beside a recalled memory that something it rests on changed. It renders nothing when nothing did. */
export function FreshnessPill({ dependencies }: { dependencies: Dependency[] }) {
  if (dependencies.length === 0) return null;
  const worst = dependencies.find(d => d.state === 'source_missing') ?? dependencies[0]!;
  return (
    <>
      <Pill tone={STATE[worst.state].tone}>{STATE[worst.state].label}</Pill>
      <span className="sr-only">It depends on {dependencies.map(d => d.target.label).join(', ')}</span>
    </>
  );
}

/** What a memory rests on at the time shown, and the way to add to it. */
export function MemoryDependencies({ profile, memory, revisionId, at }: {
  profile: string; memory: Memory; revisionId: string | null; at: { asOf: string | null; knownAsOf: string | null };
}) {
  const [adding, setAdding] = useState(false);
  const found = useQuery({
    queryKey: qk.dependencies(profile, memory.id, at),
    queryFn: ({ signal }) => memoryDependencies(profile, memory.id, at, signal),
    enabled: memory.type !== 'cluster',
    retry: false
  });
  const dependencies = found.data?.dependencies ?? [];
  if (memory.type === 'cluster' || (dependencies.length === 0 && !revisionId)) return null;
  return (
    <section className={styles.block} aria-label="Depends on">
      {dependencies.length > 0 && <SectionLabel>Depends on</SectionLabel>}
      {dependencies.map(d => <DependencyCard key={d.id} dependency={d} readOnly={Boolean(at.asOf || at.knownAsOf)} />)}
      {revisionId && <div><Button size="sm" variant="ghost" onClick={() => setAdding(true)}>Add what this depends on…</Button></div>}
      {adding && revisionId && <LinkDialog profile={profile} memory={memory} revisionId={revisionId} onClose={() => setAdding(false)} />}
    </section>
  );
}

/** Everything in a space whose support changed or went missing. */
export function FreshnessDrawer({ profile, onClose }: { profile: string; onClose: () => void }) {
  const [cursors, setCursors] = useState<(string | undefined)[]>([undefined]);
  return (
    <Drawer title="Needs review" onClose={onClose}>
      <div className={styles.head}>
        <h2>Needs review</h2>
        <IconButton icon="close" label="Close" bare onClick={onClose} />
      </div>
      <div className={styles.body}>
        <p className={styles.hint}>What these memories rest on changed. They may still be true, and nothing here changes them.</p>
        {cursors.map((cursor, i) => (
          <FreshnessPage key={cursor ?? 'first'} profile={profile} cursor={cursor}
            onMore={i === cursors.length - 1 ? next => setCursors(c => [...c, next]) : undefined} />
        ))}
      </div>
    </Drawer>
  );
}

function FreshnessPage({ profile, cursor, onMore }: { profile: string; cursor?: string; onMore?: (cursor: string) => void }) {
  const page = useQuery({ queryKey: qk.freshness(profile, cursor), queryFn: ({ signal }) => listFreshness(profile, { cursor }, signal), retry: false });
  if (page.isPending) return <Skeleton height={120} />;
  if (page.isError) return <ErrorBanner error={page.error} />;
  const next = page.data.nextCursor;
  return (
    <>
      {page.data.dependencies.length === 0 && !cursor && <EmptyInline title="Nothing to review any more." />}
      {page.data.dependencies.map(d => <DependencyCard key={d.id} dependency={d} withMemory />)}
      {next && onMore && <Button onClick={() => onMore(next)}>Show more</Button>}
    </>
  );
}

function DependencyCard({ dependency: d, withMemory, readOnly }: { dependency: Dependency; withMemory?: boolean; readOnly?: boolean }) {
  const client = useQueryClient();
  const toast = useToast();
  const [relinking, setRelinking] = useState(false);
  const refresh = () => client.invalidateQueries({ queryKey: ['profile'] });
  const review = useMutation({
    mutationFn: ({ action, target }: { action: 'confirm' | 'relink' | 'detach'; target?: string }) => reviewDependency(d, action, target),
    onSuccess: (_, { action }) => {
      toast.show({ confirm: 'Accepted as it is now', relink: 'Linked to the new place', detach: 'Link removed' }[action], 'The memory is unchanged.');
      setRelinking(false);
      refresh();
    },
    onError: error => {
      if (!(error instanceof ApiError) || error.status !== 409) return;
      toast.show('It changed meanwhile', 'It was reloaded. Look at it again before deciding.', 'error');
      refresh();
    }
  });
  const state = STATE[d.state];
  return (
    <article className={styles.card} aria-label={`${KIND[d.target.kind]}: ${d.target.label}`}>
      {withMemory && <Link className={styles.memory} to={profileUrl(d.profile, `memories/${encodeURIComponent(d.memoryId)}`)}>{d.memory}</Link>}
      <div className={styles.line}>
        <Pill tone={state.tone}>{state.label}</Pill>
        <span className={styles.kind}>{KIND[d.target.kind]}</span>
        <span className={styles.label}>{d.target.label}</span>
      </div>
      <p className={styles.hint}>
        {REASON[d.reason]}
        {d.target.kind === 'code_symbol' && d.granularity === 'file' && ' The whole file is compared.'}
        {' '}{d.checkedAt ? `Checked ${dayTime(d.checkedAt)}.` : 'Never checked.'}
      </p>
      {d.movedTo && <p className={styles.hint}>Same content found at <span className={styles.label}>{d.movedTo.label}</span></p>}
      {review.error && <ErrorBanner>{errorMessage(review.error)}</ErrorBanner>}
      {!readOnly && (
        <div className={styles.actions}>
          {ACCEPTABLE.has(d.reason) && <Button size="sm" disabled={review.isPending} onClick={() => review.mutate({ action: 'confirm' })}>Still true</Button>}
          {d.movedTo && <Button size="sm" disabled={review.isPending} onClick={() => review.mutate({ action: 'relink', target: d.movedTo!.ref })}>Use new place</Button>}
          {d.state !== 'current' && <Button size="sm" variant="ghost" onClick={() => setRelinking(true)}>Relink…</Button>}
          <Button size="sm" variant="ghost" disabled={review.isPending} onClick={() => review.mutate({ action: 'detach' })}>Remove link</Button>
        </div>
      )}
      {relinking && (
        <TargetDialog title="Relink" submit="Relink" profile={d.profile} memory={d.memoryId} text={d.memory} pending={review.isPending} error={review.error}
          onPick={target => review.mutate({ action: 'relink', target })} onClose={() => setRelinking(false)} />
      )}
    </article>
  );
}

function LinkDialog({ profile, memory, revisionId, onClose }: { profile: string; memory: Memory; revisionId: string; onClose: () => void }) {
  const client = useQueryClient();
  const toast = useToast();
  const attach = useMutation({
    mutationFn: (target: string) => attachDependency(profile, memory.id, { revisionId, target }),
    onSuccess: () => {
      toast.show('Link added', 'You will be told when it changes.');
      client.invalidateQueries({ queryKey: ['profile'] });
      onClose();
    }
  });
  return (
    <TargetDialog title="What does this depend on?" submit="Add link" profile={profile} memory={memory.id} text={memory.content}
      pending={attach.isPending} error={attach.error} onPick={target => attach.mutate(target)} onClose={onClose} />
  );
}

function TargetDialog({ title, submit, profile, memory, text, pending, error, onPick, onClose }: {
  title: string; submit: string; profile: string; memory: string; text: string; pending: boolean; error: unknown;
  onPick: (ref: string) => void; onClose: () => void;
}) {
  const [q, setQ] = useState('');
  const [picked, setPicked] = useState<string | null>(null);
  const params = { q: q.trim() || undefined, memory };
  const found = useQuery({ queryKey: qk.dependencyTargets(profile, params), queryFn: ({ signal }) => dependencyTargets(profile, params, signal), retry: false });
  const targets = found.data?.targets ?? [];
  return (
    <Dialog title={title} onClose={onClose}
      footer={(
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" disabled={!targets.some(t => t.ref === picked) || pending} onClick={() => onPick(picked!)}>{submit}</Button>
        </>
      )}>
      <p className={styles.hint}>Pick an indexed file or method, a document part, a source item or another memory. When it changes, this memory is marked for review.</p>
      <p className={styles.excerpt}>{text}</p>
      <SearchField label="Find what it depends on" placeholder="File, method, document, item or memory" value={q} onChange={setQ} autoFocus />
      <div className={styles.results}>
        {!params.q && targets.length > 0 && <span className={styles.hint}>Suggested from this memory</span>}
        {targets.map(t => (
          <button key={t.ref} type="button" className={styles.result} aria-pressed={t.ref === picked} onClick={() => setPicked(t.ref)}>
            <span className={styles.kind}>{KIND[t.kind]}</span>
            <span className={styles.label}>{t.label}</span>
          </button>
        ))}
        {params.q && found.isSuccess && targets.length === 0 && <span className={styles.hint}>Nothing here matches.</span>}
      </div>
      {found.error && <ErrorBanner error={found.error} />}
      {Boolean(error) && <ErrorBanner>{errorMessage(error)}</ErrorBanner>}
    </Dialog>
  );
}
