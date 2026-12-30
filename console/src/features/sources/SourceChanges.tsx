import { useState } from 'react';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router';
import { ApiError, errorMessage } from '../../api/client';
import { qk } from '../../api/queries';
import {
  applySourceChange, compareSourceChange, listSourceChanges, MAX_DECISION_TEXT, previewSourceChange, sourceChangeCounts,
  type SourceChange, type SourceChangeCounts, type SourceComparison, type SourceDecision, type SourceStatement
} from '../../api/sourceChanges';
import { dayTime, integer, plural } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button, IconButton, Segmented, Select, TextArea } from '../../ui/controls';
import { Badge, Card, CardHeader, EmptyInline, ErrorBanner, Pill, Skeleton } from '../../ui/display';
import { Drawer, useToast } from '../../ui/overlay';
import styles from './changes.module.css';

const DAY = 86_400_000;
type Days = '7' | '30' | '90';
type Action = SourceDecision['action'];

const STATE: Record<SourceChange['state'], string> = {
  new: 'new', changed: 'changed', reprocessed: 'read again, unchanged', converged: 'now agrees with you', disputed: 'differs from your correction', gone: 'removed'
};
const RESOLUTION: Record<NonNullable<SourceChange['resolution']>, string> = {
  keep: 'you kept your correction', revise: 'you revised your correction', flag: 'you reported a conflict',
  converged: 'the source now agrees with you', withdrawn: 'the source went back', source_removed: 'the source removed it'
};

/** The start of the period, on a whole minute, so rendering again does not ask again. */
const since = (days: Days) => new Date(Math.floor((Date.now() - Number(days) * DAY) / 60_000) * 60_000).toISOString();

export function useSourceChangeCounts(profile: string, days: Days = '7') {
  return useQuery({
    queryKey: qk.sourceChanges(profile, { counts: days }),
    queryFn: ({ signal }) => sourceChangeCounts(profile, since(days), signal),
    retry: false
  });
}

/** Counts per source; nothing for a space whose sources never changed. */
export function SourceChangesCard({ profile }: { profile: string }) {
  const [days, setDays] = useState<Days>('7');
  const [open, setOpen] = useState<string | null>(null);
  const counts = useSourceChangeCounts(profile, days);
  if (!counts.data || (counts.data.length === 0 && days === '7')) return null;
  return (
    <Card>
      <CardHeader title="What changed" sub="at the sources"
        actions={<Segmented label="Period" compact value={days} onChange={setDays}
          options={[{ value: '7', label: '7 days' }, { value: '30', label: '30 days' }, { value: '90', label: '90 days' }]} />} />
      <ul className={styles.list}>
        {counts.data.map(c => (
          <li key={c.sourceId} className={styles.row}>
            <span className={styles.source}>{c.sourceId}</span>
            {c.pending > 0 && <Badge tone="warn" sans>{plural(c.pending, 'decision')} waiting</Badge>}
            <span className={styles.meta}>{summary(c)}</span>
            <Button size="sm" aria-haspopup="dialog" aria-label={`Show changes of ${c.sourceId}`} onClick={() => setOpen(c.sourceId)}>
              {c.pending > 0 ? 'Review' : 'Show'}
            </Button>
          </li>
        ))}
      </ul>
      {open && <SourceChangesDrawer profile={profile} source={open} days={days} onClose={() => setOpen(null)} />}
    </Card>
  );
}

function summary(c: SourceChangeCounts): string {
  const parts = ([[c.added, 'new'], [c.changed, 'changed'], [c.disputed, 'against your corrections'], [c.gone, 'removed'], [c.itemsDeleted, 'items deleted']] as const)
    .filter(([n]) => n > 0).map(([n, label]) => `${integer(n)} ${label}`);
  return parts.join(' · ') || 'nothing in this period';
}

interface DrawerProps {
  profile: string;
  source?: string;
  /** Show only what waits for a decision. */
  pending?: boolean;
  days?: Days;
  onClose: () => void;
}

export function SourceChangesDrawer({ profile, source, pending, days = '90', onClose }: DrawerProps) {
  // Kept as first read, so deciding on a change does not make its card vanish.
  const [from] = useState(() => since(days));
  const pages = useInfiniteQuery({
    queryKey: ['source-changes-drawer', profile, source ?? null, pending ?? null, from],
    queryFn: async ({ signal, pageParam }) => listSourceChanges(profile, { source, pending, cursor: pageParam, limit: 50 }, signal),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: last => last.nextCursor ?? undefined,
    staleTime: Infinity, gcTime: 0, refetchOnWindowFocus: false, retry: false
  });
  const changes = pages.data?.pages.flatMap(p => p.changes).filter(c => c.pending || c.updatedAt >= from) ?? [];
  return (
    <Drawer title="Source changes" onClose={onClose}>
      <div className={styles.head}>
        <h2>{source ? `Changes at ${source}` : 'Source changes to decide'}</h2>
        <IconButton icon="close" label="Close" bare onClick={onClose} />
      </div>
      <div className={styles.body}>
        <p className={styles.hint}>A source never replaces your correction. Until you decide, both stay in memory.</p>
        {pages.isPending && <Skeleton height={160} />}
        {pages.isError && <ErrorBanner error={pages.error} />}
        {pages.isSuccess && changes.length === 0 && <EmptyInline title="Nothing changed here." />}
        {changes.map(c => (c.pending ? <Comparison key={c.id} profile={profile} change={c} /> : <Activity key={c.id} profile={profile} change={c} />))}
        {pages.hasNextPage && <Button disabled={pages.isFetchingNextPage} onClick={() => pages.fetchNextPage()}>Show more</Button>}
      </div>
    </Drawer>
  );
}

const place = (c: SourceChange) => (c.part ? `${c.item} · ${c.part}` : c.item);

function Activity({ profile, change }: { profile: string; change: SourceChange }) {
  const [open, setOpen] = useState(false);
  return (
    <article aria-label={`${place(change)}: ${STATE[change.state]}`} className={styles.activity}>
      <div className={styles.line}>
        <Pill tone="neutral">{STATE[change.state]}</Pill>
        <span className={styles.item}>{place(change)}</span>
        <span className={styles.meta}>{dayTime(change.updatedAt)}{change.resolution && ` · ${RESOLUTION[change.resolution]}`}</span>
        <Button size="sm" variant="ghost" aria-expanded={open} onClick={() => setOpen(o => !o)}>{open ? 'Hide' : 'Compare'}</Button>
      </div>
      {open && <Comparison profile={profile} change={change} />}
    </article>
  );
}

function Comparison({ profile, change }: { profile: string; change: SourceChange }) {
  const detail = useQuery({
    queryKey: qk.sourceChanges(profile, change.id),
    queryFn: ({ signal }) => compareSourceChange(profile, change.id, signal),
    retry: false
  });
  if (detail.isPending) return <Skeleton height={140} />;
  if (detail.error instanceof ApiError && detail.error.status === 404) {
    return <EmptyInline title="This change is no longer available." detail="The source item or your correction was removed." />;
  }
  if (!detail.data) return <ErrorBanner error={detail.error} />;
  const c = detail.data;
  return (
    <article aria-label={`Comparison: ${place(c.change)}`} className={styles.comparison}>
      <div className={styles.line}>
        <Pill tone={c.change.pending ? 'warn' : 'neutral'}>{c.change.pending ? 'waiting for you' : c.change.resolution ? RESOLUTION[c.change.resolution] : STATE[c.change.state]}</Pill>
        <span className={styles.item}>{place(c.change)}</span>
        <span className={styles.meta}>
          {c.change.sourceId} · {dayTime(c.change.updatedAt)}{c.change.updates > 1 && ` · ${c.change.updates} updates`}
        </span>
        {c.url && <a href={c.url} target="_blank" rel="noreferrer noopener">Open source</a>}
      </div>
      <div className={styles.sides}>
        <Side profile={profile} title="Source before" statements={c.previous} empty={c.previousAvailable ? 'Nothing recorded' : 'Previous text unavailable'} />
        <Side profile={profile} title="Source now" statements={c.latest} empty={c.change.state === 'gone' ? 'Removed' : 'Nothing new was read from this part'} />
        {c.current && <Side profile={profile} title="Your value" statements={[c.current]} empty="" />}
      </div>
      {c.version && c.current && <Decide key={c.change.id} profile={profile} comparison={c} version={c.version} mine={c.current.content} />}
    </article>
  );
}

function Side({ profile, title, statements, empty }: { profile: string; title: string; statements: SourceStatement[]; empty: string }) {
  return (
    <section aria-label={title} className={styles.side}>
      <h3>{title}</h3>
      {statements.length === 0 && <p className={styles.hint}>{empty}</p>}
      {statements.map(s => (
        <div key={s.memoryId} className={styles.statement}>
          <p>{s.content}</p>
          <span className={styles.meta}>
            {s.date && dayTime(s.date)} <Link to={profileUrl(profile, `memories/${encodeURIComponent(s.memoryId)}`)}>Open memory</Link>
          </span>
        </div>
      ))}
    </section>
  );
}

function Decide({ profile, comparison, version, mine }: { profile: string; comparison: SourceComparison; version: string; mine: string }) {
  const client = useQueryClient();
  const toast = useToast();
  const { latest, change } = comparison;
  const [action, setAction] = useState<Action>('keep');
  const [texts, setTexts] = useState({ keep: '', revise: mine, flag: '' });
  const [chosen, setChosen] = useState('');
  const text = texts[action].trim();
  const target = latest.length === 1 ? latest[0].revisionId : latest.some(s => s.revisionId === chosen) ? chosen : '';
  const decision: SourceDecision = {
    action, version, ...(action !== 'keep' && { text }), ...(action === 'flag' && target && { statementRevision: target })
  };
  // Memories, conflicts, the wiki and the counts can all change with a decision.
  const refresh = () => client.invalidateQueries({ queryKey: ['profile'] });
  const stale = (error: unknown) => {
    if (!(error instanceof ApiError) || error.status !== 409) return;
    toast.show('This changed meanwhile', 'It was reloaded. Your text is still here.', 'error');
    preview.reset();
    refresh();
  };
  const preview = useMutation({ mutationFn: () => previewSourceChange(profile, change.id, decision), onError: stale });
  const apply = useMutation({
    mutationFn: (previewToken: string) => applySourceChange(profile, change.id, { ...decision, previewToken }),
    onSuccess: () => {
      toast.show('Decision saved', action === 'keep' ? 'Your correction stays.' : action === 'revise' ? 'Your correction was revised.' : 'The conflict was reported.');
      refresh();
    },
    onError: stale
  });
  const edit = (change: () => void) => {
    preview.reset();
    apply.reset();
    change();
  };
  const error = preview.error ?? apply.error;
  const flaggable = latest.length > 0;
  const ready = action === 'keep' || (text !== '' && (action !== 'flag' || target !== ''));
  return (
    <form className={styles.form} onSubmit={e => { e.preventDefault(); preview.mutate(); }}>
      <Segmented label="Decision" value={action} onChange={next => edit(() => setAction(next))}
        options={[{ value: 'keep', label: 'Keep mine' }, { value: 'revise', label: 'Revise mine' }, ...(flaggable ? [{ value: 'flag' as const, label: 'Report conflict' }] : [])]} />
      {action === 'flag' && latest.length > 1 && (
        <label>
          <span>Which statement of the source</span>
          <Select value={target} onChange={e => edit(() => setChosen(e.target.value))}>
            <option value="">Choose…</option>
            {latest.map(s => <option key={s.revisionId} value={s.revisionId}>{s.content}</option>)}
          </Select>
        </label>
      )}
      {action !== 'keep' && (
        <label>
          <span>{action === 'revise' ? 'Your new value' : 'Why the two disagree'}</span>
          <TextArea rows={2} maxLength={action === 'flag' ? 1000 : MAX_DECISION_TEXT} value={texts[action]}
            onChange={e => edit(() => setTexts(t => ({ ...t, [action]: e.target.value })))} />
        </label>
      )}
      {error != null && <ErrorBanner>{errorMessage(error)}</ErrorBanner>}
      {preview.data ? (
        <div role="group" aria-label="What will happen" className={styles.preview}>
          <ul>{preview.data.effects.map(effect => <li key={effect}>{effect}</li>)}</ul>
          <div className={styles.actions}>
            <Button size="sm" variant="primary" disabled={apply.isPending} onClick={() => apply.mutate(preview.data.previewToken)}>Confirm</Button>
            <Button size="sm" variant="ghost" disabled={apply.isPending} onClick={() => edit(() => {})}>Back</Button>
          </div>
        </div>
      ) : (
        <div className={styles.actions}><Button type="submit" size="sm" disabled={!ready || preview.isPending}>Continue</Button></div>
      )}
    </form>
  );
}
