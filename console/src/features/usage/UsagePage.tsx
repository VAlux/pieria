import { useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router';
import { qk } from '../../api/queries';
import { clearUsage, readUsage, type Usage, type UsageActor, type UsageCounts } from '../../api/usage';
import { dayTime, integer, plural } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button, LinkButton, Segmented } from '../../ui/controls';
import { Badge, Card, CardHeader, EmptyState, ErrorBanner, Kpi, Page, PageHeader, SkeletonRows } from '../../ui/display';
import { Dialog } from '../../ui/overlay';
import { useProfile } from '../shell/context';
import styles from './usage.module.css';

const ACTORS: Record<UsageActor, string> = { person: 'People', agent: 'Agents' };
const NO_DATA = 'Insufficient data';

/** "2 of 6", or a plain statement that nobody could have told us. */
const rate = (part: number, whole: number) => whole === 0 ? NO_DATA : `${integer(part)} of ${integer(whole)}`;

function unmeasured(counts: UsageCounts, reporting: number) {
  const silent = counts.delivered - reporting;
  return silent > 0 ? `${plural(silent, 'run')} unmeasured` : undefined;
}

export function UsagePage() {
  const profile = useProfile();
  const [days, setDays] = useState('7');
  const [clearing, setClearing] = useState(false);
  const usage = useQuery({ queryKey: qk.usage(profile, Number(days)), queryFn: ({ signal }) => readUsage(profile, Number(days), signal) });
  return (
    <Page>
      <PageHeader crumb={<>{profile} / Operations</>} title="Usage" />
      {usage.isPending && <SkeletonRows rows={4} />}
      {usage.error && <ErrorBanner error={usage.error} />}
      {usage.data && !usage.data.enabled && (
        <EmptyState title="Usage is not counted for this profile"
          actions={<LinkButton to={profileUrl(profile, 'config')}>Open profile config</LinkButton>}>
          Switch it on under Usage to see which memories agents receive, open and report as used. Counts stay on this machine
          for 30 days and hold no text.
        </EmptyState>
      )}
      {usage.data?.enabled && <>
        <div className={styles.bar}>
          <Segmented label="Period" value={days} onChange={setDays}
            options={['1', '7', '30'].map(value => ({ value, label: value === '1' ? 'Today' : `${value} days` }))} />
          {usage.data.since && <span className={styles.note}>Collecting since {dayTime(usage.data.since)}</span>}
          <span className={styles.grow} />
          <Button onClick={() => setClearing(true)}>Clear data…</Button>
        </div>
        <p className={styles.note}>
          Reports are voluntary. A client that sends none is left out of the rates, not counted as “not used”. A memory that was used
          may still be wrong: Pieria does not know how the work turned out.
        </p>
        {usage.data.dropped > 0 && <ErrorBanner>{plural(usage.data.dropped, 'event')} could not be saved, so these numbers are too low.</ErrorBanner>}
        <Report profile={profile} usage={usage.data} />
      </>}
      {clearing && <ClearDialog profile={profile} onClose={() => setClearing(false)} />}
    </Page>
  );
}

function Report({ profile, usage }: { profile: string; usage: Usage }) {
  if (!usage.totals.length) {
    return <EmptyState title={NO_DATA}>No measured delivery in this period. Clients take part by asking for context with usage reporting.</EmptyState>;
  }
  return <>
    {usage.totals.map(({ actor, counts }) => (
      <Card key={actor} aria-label={ACTORS[actor]}>
        <CardHeader title={ACTORS[actor]} sub="each memory version once per run" />
        <div className={styles.kpis}>
          <Kpi label="Delivered" value={integer(counts.delivered)} note={counts.partial > 0 ? `${integer(counts.partial)} only in part` : undefined} />
          <Kpi label="Opened after delivery" value={rate(counts.opened, counts.delivered)}
            note={counts.inspected > 0 ? `${integer(counts.inspected)} opened without a delivery` : undefined} />
          <Kpi label="Mentioned" value={rate(counts.mentioned, counts.mentionReporting)} note={unmeasured(counts, counts.mentionReporting)} />
          <Kpi label="Reported as used" value={rate(counts.applied, counts.applyReporting)} note={unmeasured(counts, counts.applyReporting)} />
        </div>
      </Card>
    ))}
    <Card flush aria-label="Memories">
      <CardHeader title="Memories" sub={usage.versionsTruncated ? `the first ${usage.versions.length} versions` : 'by version'} />
      <div className={styles.tableWrap}>
        <table>
          <thead><tr><th>Memory</th><th>By</th><th>Delivered</th><th>Opened</th><th>Mentioned</th><th>Used</th></tr></thead>
          <tbody>
            {usage.versions.map(v => (
              <tr key={v.revisionId + v.actor}>
                <td className={styles.memory}>
                  <Link to={profileUrl(profile, `memories/${encodeURIComponent(v.memoryId)}`)}>{v.excerpt}</Link>
                  {!v.current && <> <Badge tone="neutral" sans>earlier version</Badge></>}
                </td>
                <td>{ACTORS[v.actor]}</td>
                <Cells counts={v.counts} />
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </Card>
    <Card flush aria-label="By day and client">
      <CardHeader title="By day and client" sub="day of delivery, UTC" />
      <div className={styles.tableWrap}>
        <table>
          <thead><tr><th>Day</th><th>Client</th><th>Delivered</th><th>Opened</th><th>Mentioned</th><th>Used</th></tr></thead>
          <tbody>
            {usage.cohorts.map(c => (
              <tr key={c.day + c.client + c.actor}><td>{c.day}</td><td>{c.client}</td><Cells counts={c.counts} /></tr>
            ))}
          </tbody>
        </table>
      </div>
    </Card>
  </>;
}

function Cells({ counts }: { counts: UsageCounts }) {
  return <>
    <td>{integer(counts.delivered)}</td>
    <td>{counts.delivered === 0 && counts.inspected > 0 ? `${integer(counts.inspected)} without a delivery` : rate(counts.opened, counts.delivered)}</td>
    <td>{rate(counts.mentioned, counts.mentionReporting)}</td>
    <td>{rate(counts.applied, counts.applyReporting)}</td>
  </>;
}

function ClearDialog({ profile, onClose }: { profile: string; onClose: () => void }) {
  const client = useQueryClient();
  const clear = useMutation({
    mutationFn: () => clearUsage(profile),
    onSuccess: async () => {
      await client.invalidateQueries({ queryKey: [...qk.profile(profile), 'usage'] });
      onClose();
    }
  });
  return (
    <Dialog title="Clear usage data?" onClose={onClose} footer={<>
      <Button onClick={onClose}>Cancel</Button>
      <Button variant="danger" disabled={clear.isPending} onClick={() => clear.mutate()}>Clear data</Button>
    </>}>
      <p>This deletes everything counted for {profile} and starts again from zero. Counting stays on, and memories are not touched.</p>
      {clear.error && <ErrorBanner error={clear.error} />}
    </Dialog>
  );
}
