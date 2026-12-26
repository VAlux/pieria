import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { errorMessage } from '../../api/client';
import { listConflicts, MAX_CONFLICT_TEXT, openConflict } from '../../api/conflicts';
import { qk, useMemory, useMemorySearch } from '../../api/queries';
import type { Memory } from '../../api/types';
import { originLabel } from '../../lib/origin';
import { plural } from '../../lib/format';
import { Button, SearchField, TextArea } from '../../ui/controls';
import { ErrorBanner, TypeChip } from '../../ui/display';
import { Dialog, useToast } from '../../ui/overlay';
import { ConflictDrawer, DisputedButton, type At } from './ConflictDrawer';
import styles from './conflicts.module.css';

/** A memory's conflicts at the time shown, and the way to report one. */
export function MemoryConflicts({ profile, memory, revisionId, at }: { profile: string; memory: Memory; revisionId: string | null; at: At }) {
  const [dialog, setDialog] = useState<'report' | 'all' | null>(null);
  const params = { memory: memory.id, state: 'all' as const, limit: 200, ...at };
  const found = useQuery({
    queryKey: qk.conflicts(profile, params),
    queryFn: ({ signal }) => listConflicts(profile, params, signal),
    enabled: memory.type !== 'cluster',
    retry: false
  });
  if (memory.type === 'cluster') return null;
  const conflicts = found.data?.conflicts ?? [];
  const open = conflicts.filter(c => c.state === 'open');
  const explained = conflicts.length - open.length;
  return (
    <div className={styles.notice}>
      {open.length > 0 && <DisputedButton profile={profile} memory={memory.id} at={at} />}
      {explained > 0 && <Button size="sm" variant="ghost" onClick={() => setDialog('all')}>{plural(explained, 'explained conflict')}</Button>}
      {revisionId && <Button size="sm" variant="ghost" onClick={() => setDialog('report')}>Report a conflict…</Button>}
      {dialog === 'all' && <ConflictDrawer profile={profile} filter={{ memory: memory.id, state: 'explained' }} at={at} onClose={() => setDialog(null)} />}
      {dialog === 'report' && revisionId && <ReportConflict profile={profile} memory={memory} revisionId={revisionId} onClose={() => setDialog(null)} />}
    </div>
  );
}

function ReportConflict({ profile, memory, revisionId, onClose }: { profile: string; memory: Memory; revisionId: string; onClose: () => void }) {
  const client = useQueryClient();
  const toast = useToast();
  const [q, setQ] = useState('');
  const [otherId, setOtherId] = useState<string | null>(null);
  const [reason, setReason] = useState('');
  const found = useMemorySearch(profile, { q: q.trim(), limit: 20 });
  // The list may be older than the memory; the full record names the assertion that holds now.
  const other = useMemory(profile, otherId);
  const otherRevision = other.data?.id === otherId ? other.data?.validity?.[0]?.revisionId : undefined;
  const candidates = (found.data?.items ?? []).flatMap(item => (item.memory && item.memory.id !== memory.id && item.memory.type !== 'cluster' ? [item.memory] : []));
  const report = useMutation({
    mutationFn: () => openConflict(profile, { leftRevisionId: revisionId, rightRevisionId: otherRevision!, reason: reason.trim() }),
    onSuccess: conflict => {
      toast.show(conflict.state === 'open' ? 'Conflict recorded' : 'This conflict was already explained', 'Both memories stay as they are.');
      client.invalidateQueries({ queryKey: ['profile'] });
      onClose();
    }
  });
  return (
    <Dialog title="Report a conflict" onClose={onClose}
      footer={(
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" disabled={!otherRevision || !reason.trim() || report.isPending} onClick={() => report.mutate()}>Report conflict</Button>
        </>
      )}>
      <p className={styles.hint}>Pick the memory that disagrees with this one. Neither is changed or preferred.</p>
      <p className={styles.excerpt}>{memory.content}</p>
      <SearchField label="Find the other memory" placeholder="Find the other memory" value={q} onChange={setQ} autoFocus />
      <div className={styles.results}>
        {candidates.map(m => (
          <button key={m.id} type="button" className={styles.result} aria-pressed={m.id === otherId} onClick={() => setOtherId(m.id)}>
            <TypeChip type={m.type} />
            <span>{m.content}{m.origin && ` (${originLabel(m.origin)})`}</span>
          </button>
        ))}
        {found.isSuccess && candidates.length === 0 && <span className={styles.hint}>No other memory matches.</span>}
      </div>
      {other.isSuccess && other.data.id === otherId && !otherRevision && <ErrorBanner>That memory does not hold now, so it cannot be part of a new conflict.</ErrorBanner>}
      <div className={styles.form}>
        <label>
          <span>What disagrees</span>
          <TextArea rows={2} maxLength={MAX_CONFLICT_TEXT} value={reason} onChange={e => setReason(e.target.value)} />
        </label>
      </div>
      {report.error && <ErrorBanner>{errorMessage(report.error)}</ErrorBanner>}
    </Dialog>
  );
}
