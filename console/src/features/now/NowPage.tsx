import { useEffect, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { asOfForDay, correctAttention, getNow, today, type AttentionPatch, type NowGroup, type NowItem } from '../../api/now';
import { errorMessage } from '../../api/client';
import { qk } from '../../api/queries';
import { integer } from '../../lib/format';
import { Button, TextInput, cx } from '../../ui/controls';
import { Card, EmptyInline, ErrorBanner, Page, PageHeader, SkeletonRows } from '../../ui/display';
import { useToast } from '../../ui/overlay';
import { useProfile } from '../shell/context';
import { NowItemRow } from './NowItemRow';
import styles from './now.module.css';

/** What is open before the person touches it: groups 1 and 2, and 3 when something is in it. */
const openByDefault = (group: NowGroup) => (group.group <= 2 ? true : group.group === 3 ? group.count > 0 : false);

export function NowPage() {
  const profile = useProfile();
  const client = useQueryClient();
  const toast = useToast();
  const [day, setDay] = useState<string | null>(null);
  const asOf = day ? asOfForDay(day) : undefined;
  const [corrected, setCorrected] = useState<Record<string, NowItem>>({});
  const [more, setMore] = useState<Record<number, { items: NowItem[]; nextCursor: string | null }>>({});
  const [opened, setOpened] = useState<Record<number, boolean>>({});
  useEffect(() => { setCorrected({}); setMore({}); setOpened({}); }, [profile, asOf]);

  const now = useQuery({ queryKey: qk.now(profile, asOf), queryFn: ({ signal }) => getNow(profile, { asOf }, signal) });

  const correct = useMutation({
    mutationFn: ({ id, patch }: { id: string; patch: AttentionPatch }) => correctAttention(profile, id, patch),
    onSuccess: async updated => {
      setCorrected(c => ({ ...c, [updated.memoryId]: updated }));
      // Once the lists are read again, the first page is the truth: appended pages came from an older cursor
      // and would repeat or misplace rows, so they and the local snapshots are dropped.
      await client.invalidateQueries({ queryKey: ['profile', profile, 'now'] });
      setCorrected({});
      setMore({});
    },
    onError: error => toast.show('Could not save the correction', errorMessage(error), 'error')
  });

  const loadMore = useMutation({
    mutationFn: (group: NowGroup) => getNow(profile, { asOf, group: group.group, cursor: more[group.group]?.nextCursor ?? group.nextCursor ?? undefined }),
    onSuccess: (response, group) => {
      const page = response.groups.find(g => g.group === group.group);
      if (!page) return;
      setMore(m => ({ ...m, [group.group]: { items: [...(m[group.group]?.items ?? []), ...page.items], nextCursor: page.nextCursor } }));
    },
    onError: error => toast.show('Could not load more', errorMessage(error), 'error')
  });

  const data = now.data;
  return (
    <Page>
      <PageHeader crumb={<>{profile} / Now</>} title={`Now · ${profile}`}
        meta={data && data.waiting > 0 ? <span className={styles.waiting}>{integer(data.waiting)} waiting for assessment</span> : undefined}
        actions={(
          <label className={styles.asOf}>
            <span>As of</span>
            <TextInput type="date" mono value={day ?? today()} onChange={e => setDay(e.target.value || null)} />
          </label>
        )} />

      {now.isPending && <SkeletonRows rows={6} />}
      {now.isError && <ErrorBanner error={now.error} />}
      {data && data.groups.map(group => {
        const isOpen = opened[group.group] ?? openByDefault(group);
        const extra = more[group.group];
        const seen = new Set<string>();
        const items = [...group.items, ...(extra?.items ?? [])].filter(i => !seen.has(i.memoryId) && seen.add(i.memoryId));
        const nextCursor = extra ? extra.nextCursor : group.nextCursor;
        return (
          <Card key={group.group} flush as="section" aria-labelledby={`now-g${group.group}`}>
            <h2 id={`now-g${group.group}`} className={styles.groupHeading}>
              <button type="button" aria-expanded={isOpen} className={styles.groupButton}
                onClick={() => setOpened(o => ({ ...o, [group.group]: !isOpen }))}>
                <span aria-hidden="true" className={cx(styles.marker, group.group <= 2 && styles.markerImportant)}>{group.group <= 2 ? '●' : '○'}</span>
                <span>{group.title}</span>
                <span className={styles.count}>({integer(group.count)})</span>
                <span aria-hidden="true" className={styles.spacer} />
                <span aria-hidden="true" className={styles.hint}>{isOpen ? '' : 'collapsed ▸'}</span>
              </button>
            </h2>
            {isOpen && (items.length === 0
              ? <EmptyInline title="Nothing here" />
              : (
                <>
                  <ul className={styles.list}>
                    {items.map(item => (
                      <NowItemRow key={item.memoryId} asOf={asOf} item={corrected[item.memoryId] ?? item} profile={profile} multiSpace={data.multiSpace}
                        busy={correct.isPending} onCorrect={patch => correct.mutate({ id: item.memoryId, patch })} />
                    ))}
                  </ul>
                  {nextCursor && (
                    <div className={styles.more}>
                      <Button size="sm" disabled={loadMore.isPending} onClick={() => loadMore.mutate(group)}>Show more</Button>
                    </div>
                  )}
                </>
              ))}
          </Card>
        );
      })}
    </Page>
  );
}
