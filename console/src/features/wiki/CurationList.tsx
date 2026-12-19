import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { qk } from '../../api/queries';
import { wikiCuration, type WikiCurationEntry } from '../../api/wiki';
import { Select } from '../../ui/controls';
import { ErrorBanner, Skeleton } from '../../ui/display';
import styles from './wiki.module.css';

const FILTERS = ['all', 'topic', 'merge', 'child', 'drop', 'waiting'] as const;
type Filter = (typeof FILTERS)[number];

const matches = (entry: WikiCurationEntry, filter: Filter) =>
  filter === 'all' || (filter === 'waiting' ? entry.waiting : entry.action === filter);

/** What the subject became after the budget and every merge and child chain: page, glossary under a page, or hidden. */
const result = (entry: WikiCurationEntry) =>
  entry.state === 'glossary' && entry.parentTitle ? `glossary under ${entry.parentTitle}` : entry.state;

/** Every curation candidate and decision, by prior, with the model's reason and what it led to. */
export function CurationList({ profile }: { profile: string }) {
  const [filter, setFilter] = useState<Filter>('all');
  const curation = useQuery({ queryKey: qk.wikiCuration(profile), queryFn: ({ signal }) => wikiCuration(profile, signal) });
  if (curation.isError) return <ErrorBanner error={curation.error} />;
  if (!curation.data) return <Skeleton height={160} />;
  const entries = [...curation.data.entries].sort((a, b) => b.prior - a.prior).filter(e => matches(e, filter));
  return (
    <section aria-label="Why these topics?" className={styles.curation}>
      <label className={styles.curationFilter}>
        <span>Decision</span>
        <Select aria-label="Filter by decision" value={filter} onChange={e => setFilter(e.target.value as Filter)}>
          {FILTERS.map(f => <option key={f} value={f}>{f}</option>)}
        </Select>
      </label>
      {entries.length === 0 && <span className={styles.note}>No subjects match.</span>}
      {entries.length > 0 && (
        <div className={styles.tableWrap}>
          <table className={styles.table}>
            <thead>
              <tr>
                <th scope="col">Title</th><th scope="col">Decision</th><th scope="col">Result</th>
                <th scope="col">Decided title</th><th scope="col">Into</th><th scope="col">Reason</th><th scope="col">Support</th>
                <th scope="col">Places</th><th scope="col">Share</th>
              </tr>
            </thead>
            <tbody>
              {entries.map(e => (
                <tr key={e.id}>
                  <td>{e.title}{e.name !== e.title && <span className={styles.note}> renamed from {e.name}</span>}</td>
                  <td>{e.waiting ? 'waiting' : e.action}</td>
                  <td>{result(e)}</td>
                  <td>{e.decidedTitle ?? ''}</td>
                  <td>{e.intoTitle ?? ''}</td>
                  <td>{e.reason ?? ''}</td>
                  <td>{e.support}</td>
                  <td>{e.places}</td>
                  <td>{e.share.toFixed(1)}%</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}
