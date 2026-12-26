import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router';
import { ApiError, errorMessage } from '../../api/client';
import {
  explainConflict, getConflict, listConflicts, MAX_CONFLICT_TEXT, reopenConflict,
  type Conflict, type ConflictListParams, type ConflictNotice, type ConflictSide, type ConflictVersion
} from '../../api/conflicts';
import { qk } from '../../api/queries';
import { dayTime } from '../../lib/format';
import { originLabel } from '../../lib/origin';
import { profileUrl } from '../../lib/routes';
import { Button, IconButton, TextArea } from '../../ui/controls';
import { EmptyInline, ErrorBanner, Pill, Skeleton, TypeChip } from '../../ui/display';
import { Drawer, useToast } from '../../ui/overlay';
import { CitationChip } from '../documents/CitationChip';
import styles from './conflicts.module.css';

export interface At {
  asOf?: string | null;
  knownAsOf?: string | null;
}

const ACTION: Record<ConflictVersion['action'], string> = { open: 'Reported', explain: 'Explained', reopen: 'Reopened' };

/** Opens the comparison drawer. Shown only where there is an open conflict. */
export function DisputedButton({ profile, notices, memory, at }: { profile: string; notices?: ConflictNotice[]; memory?: string; at?: At }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <button type="button" className={styles.disputed} aria-haspopup="dialog" title="Compare the conflicting memories" onClick={() => setOpen(true)}>
        Disputed
      </button>
      {open && (
        <ConflictDrawer profile={profile} at={at} onClose={() => setOpen(false)}
          {...(notices ? { conflicts: notices.map(n => n.conflict) } : { filter: { memory, state: 'open' } })} />
      )}
    </>
  );
}

interface DrawerProps {
  profile: string;
  /** The conflicts to show; without them, those `filter` finds in `profile`. */
  conflicts?: Conflict[];
  filter?: ConflictListParams;
  at?: At;
  onClose: () => void;
}

/** Both sides of each conflict next to each other, with no side preferred. */
export function ConflictDrawer({ profile, conflicts, filter, at = {}, onClose }: DrawerProps) {
  const [cursors, setCursors] = useState<(string | undefined)[]>([undefined]);
  return (
    <Drawer title="Conflicts" onClose={onClose}>
      <div className={styles.head}>
        <h2>Conflicts</h2>
        <IconButton icon="close" label="Close" bare onClick={onClose} />
      </div>
      <div className={styles.body}>
        <p className={styles.hint}>
          Both sides stay in memory and in recall. To replace a wrong one, open it and use Correct or End validity.
        </p>
        {conflicts
          ? conflicts.map(c => <ConflictCard key={c.id} conflict={c} at={at} />)
          : cursors.map((cursor, i) => (
            <ConflictPage key={cursor ?? 'first'} profile={profile} params={{ ...filter, ...at, cursor }} at={at}
              onMore={i === cursors.length - 1 ? next => setCursors(c => [...c, next]) : undefined} />
          ))}
      </div>
    </Drawer>
  );
}

function ConflictPage({ profile, params, at, onMore }: { profile: string; params: ConflictListParams; at: At; onMore?: (cursor: string) => void }) {
  // Kept as first read, so explaining a conflict does not make its card vanish from the open list.
  const page = useQuery({ queryKey: ['conflict-drawer', profile, params], queryFn: ({ signal }) => listConflicts(profile, params, signal), staleTime: Infinity, gcTime: 0, refetchOnWindowFocus: false });
  if (page.isPending) return <Skeleton height={160} />;
  if (page.isError) return <ErrorBanner error={page.error} />;
  const next = page.data.nextCursor;
  return (
    <>
      {page.data.conflicts.length === 0 && !params.cursor && <EmptyInline title="No conflicts here any more." />}
      {page.data.conflicts.map(c => <ConflictCard key={c.id} conflict={c} at={at} />)}
      {next && onMore && <Button onClick={() => onMore(next)}>Show more</Button>}
    </>
  );
}

function ConflictCard({ conflict, at }: { conflict: Conflict; at: At }) {
  const client = useQueryClient();
  const toast = useToast();
  const { profile, id } = conflict;
  const [text, setText] = useState('');
  const [history, setHistory] = useState(false);
  const historical = Boolean(at.asOf || at.knownAsOf);
  const detail = useQuery({
    queryKey: qk.conflict(profile, id, at),
    queryFn: ({ signal }) => getConflict(profile, id, at, signal),
    retry: false
  });
  const current = detail.data ?? conflict;
  const open = current.state === 'open';

  // A conflict changes recall, the wiki, clusters and Now, in this space and every space above it.
  const refresh = () => client.invalidateQueries({ queryKey: ['profile'] });
  const change = useMutation({
    mutationFn: () => (open
      ? explainConflict(profile, id, { expectedVersionId: current.version.id, explanation: text.trim() })
      : reopenConflict(profile, id, { expectedVersionId: current.version.id, reason: text.trim() })),
    onSuccess: () => {
      toast.show(open ? 'Conflict explained' : 'Conflict reopened', 'Both memories are unchanged.');
      setText('');
      refresh();
    },
    onError: error => {
      if (!(error instanceof ApiError) || error.status !== 409) return;
      toast.show('The conflict changed meanwhile', 'It was reloaded. Your text is still here.', 'error');
      refresh();
    }
  });
  const gone = detail.error instanceof ApiError && detail.error.status === 404;
  if (gone) return <EmptyInline title="This conflict is no longer visible." detail="One of its memories was corrected, ended or forgotten." />;

  return (
    <article aria-label={`Conflict: ${current.version.reason}`} className={styles.conflict}>
      <div className={styles.state}>
        <Pill tone={open ? 'warn' : 'ok'}>{open ? 'unresolved' : 'explained'}</Pill>
        <span>{ACTION[current.version.action].toLowerCase()} {dayTime(current.version.recordedFrom)}</span>
      </div>
      <div className={styles.sides}>
        <Side profile={profile} side={current.left} />
        <Side profile={profile} side={current.right} />
      </div>
      <p className={styles.quote}><strong>Reason:</strong> {current.version.reason}</p>
      {current.version.explanation && <p className={styles.quote}><strong>Explanation:</strong> {current.version.explanation}</p>}
      {(current.versions?.length ?? 0) > 1 && (
        <Button size="sm" variant="ghost" aria-expanded={history} onClick={() => setHistory(h => !h)}>
          {history ? 'Hide history' : `History (${current.versions!.length})`}
        </Button>
      )}
      {history && (
        <ol aria-label="Conflict history" className={styles.history}>
          {current.versions?.map(v => (
            <li key={v.id}>{ACTION[v.action]} {dayTime(v.recordedFrom)}: {v.explanation ?? v.reason}</li>
          ))}
        </ol>
      )}
      {historical ? <p className={styles.hint}>This is a past view. Go back to now to explain or reopen it.</p> : (
        <form className={styles.form} onSubmit={e => { e.preventDefault(); change.mutate(); }}>
          <label>
            <span>{open ? 'Why both can stand, or what settles it' : 'Why it is a conflict again'}</span>
            <TextArea rows={2} maxLength={MAX_CONFLICT_TEXT} value={text} onChange={e => setText(e.target.value)} />
          </label>
          {change.error && <ErrorBanner>{errorMessage(change.error)}</ErrorBanner>}
          <div className={styles.actions}>
            <Button type="submit" size="sm" disabled={!text.trim() || change.isPending}>{open ? 'Mark as explained' : 'Reopen'}</Button>
          </div>
        </form>
      )}
    </article>
  );
}

function Side({ profile, side }: { profile: string; side: ConflictSide }) {
  return (
    <section className={styles.side}>
      <div className={styles.sideMeta}>
        <TypeChip type={side.type} />
        <span>{side.origin ? originLabel(side.origin) : 'your memory'}</span>
      </div>
      <p className={styles.excerpt}>{side.excerpt}</p>
      {side.citation && <CitationChip citation={side.citation} profile={profile} />}
      <span className={styles.sideMeta}>
        True {side.validFrom ? `from ${dayTime(side.validFrom)}` : 'always'}{side.validTo ? ` until ${dayTime(side.validTo)}` : ''}
      </span>
      <Link to={profileUrl(profile, `memories/${encodeURIComponent(side.memoryId)}`)}>Open memory</Link>
    </section>
  );
}

/** One line above generated text whose sources conflict; nothing when there are none. */
export function ConflictNoticeLine({ profile, notices, at }: { profile: string; notices?: ConflictNotice[]; at?: At }) {
  if (!notices?.length) return null;
  return (
    <p className={styles.notice}>
      <DisputedButton profile={profile} notices={notices} at={at} />
      <span>{notices.length === 1 ? 'Two memories disagree here.' : `${notices.length} conflicts between memories here.`} Neither side is preferred.</span>
    </p>
  );
}
