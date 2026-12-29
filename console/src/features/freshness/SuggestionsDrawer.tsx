import { useState } from 'react';
import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { errorMessage } from '../../api/client';
import { acceptSuggestions, dismissSuggestions, listSuggestions, type Suggestion } from '../../api/freshness';
import { qk } from '../../api/queries';
import { plural } from '../../lib/format';
import { Button, Checkbox, IconButton } from '../../ui/controls';
import { EmptyInline, ErrorBanner, Skeleton } from '../../ui/display';
import { Drawer, useToast } from '../../ui/overlay';
import styles from './freshness.module.css';

const keyOf = (s: Suggestion) => `${s.revisionId} ${s.target.ref}`;

/** Code that memories name, offered as links across a space. Nothing is linked until accepted. */
export function SuggestionsDrawer({ profile, onClose }: { profile: string; onClose: () => void }) {
  const client = useQueryClient();
  const toast = useToast();
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const found = useInfiniteQuery({
    queryKey: qk.dependencySuggestions(profile),
    queryFn: ({ pageParam, signal }) => listSuggestions(profile, pageParam, signal),
    initialPageParam: undefined as string | undefined,
    getNextPageParam: page => page.nextCursor ?? undefined
  });
  const loaded = found.data?.pages.flatMap(page => page.suggestions) ?? [];
  const chosen = loaded.filter(s => selected.has(keyOf(s)));
  const settled = () => {
    setSelected(new Set());
    client.invalidateQueries({ queryKey: ['profile'] });
  };
  const accept = useMutation({
    mutationFn: () => acceptSuggestions(profile, chosen),
    onSuccess: ({ outcomes }) => {
      const stale = outcomes.filter(outcome => outcome === 'stale').length;
      toast.show(`${plural(outcomes.length - stale, 'link')} accepted`,
        stale ? `${stale} changed since it was shown and was left out.` : undefined);
    },
    onError: error => toast.show('Could not accept the links', errorMessage(error), 'error'),
    onSettled: settled
  });
  const dismiss = useMutation({
    mutationFn: () => dismissSuggestions(profile, chosen),
    onSuccess: () => toast.show(`${plural(chosen.length, 'suggestion')} dismissed`),
    onError: error => toast.show('Could not dismiss the suggestions', errorMessage(error), 'error'),
    onSettled: settled
  });
  const busy = accept.isPending || dismiss.isPending;
  const toggle = (key: string, on: boolean) => setSelected(before => {
    const next = new Set(before);
    if (on) next.add(key);
    else next.delete(key);
    return next;
  });
  const count = chosen.length > 0 ? ` ${chosen.length}` : '';

  return (
    <Drawer title="Suggested links" onClose={onClose}>
      <div className={styles.head}>
        <h2>Suggested links</h2>
        <IconButton icon="close" label="Close" bare onClick={onClose} />
      </div>
      <div className={styles.body}>
        <p className={styles.hint}>These memories name code in the index. A link warns you when that code changes.</p>
        <p className={styles.hint}>Accepting means this holds against the code as indexed now, not when it was written.</p>
        {found.isError && <ErrorBanner error={found.error} />}
        {found.isPending && <Skeleton height={120} />}
        {found.isSuccess && loaded.length === 0 && !found.hasNextPage && <EmptyInline title="No suggestions." detail="Memories that name an indexed file or symbol appear here." />}
        {found.isSuccess && (loaded.length > 0 || found.hasNextPage) && (
          <div className={styles.actions}>
            <Checkbox checked={chosen.length === loaded.length && loaded.length > 0} onChange={on => setSelected(new Set(on ? loaded.map(keyOf) : []))}>Select all {loaded.length}</Checkbox>
            <Button size="sm" variant="primary" disabled={busy || chosen.length === 0} onClick={() => accept.mutate()}>Accept{count}</Button>
            <Button size="sm" variant="ghost" disabled={busy || chosen.length === 0} onClick={() => dismiss.mutate()}>Dismiss{count}</Button>
          </div>
        )}
        {loaded.map(s => {
          const key = keyOf(s);
          return (
            <Checkbox key={key} className={styles.suggestion} checked={selected.has(key)} onChange={on => toggle(key, on)}>
              <span className={styles.suggestionText}>
                <span>{s.memory}</span>
                <span className={styles.label}>{s.target.label}</span>
              </span>
            </Checkbox>
          );
        })}
        {found.hasNextPage && <Button disabled={found.isFetchingNextPage} onClick={() => found.fetchNextPage()}>Show more</Button>}
      </div>
    </Drawer>
  );
}
