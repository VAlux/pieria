import { useEffect, useMemo, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router';
import { ApiError, errorMessage } from '../../api/client';
import { globalConfig, restartDaemon, saveGlobalConfig, type GlobalConfigEntry } from '../../api/config';
import { daemonHealth } from '../../api/profiles';
import { qk, useStatus } from '../../api/queries';
import { plural } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button, LinkButton, cx } from '../../ui/controls';
import { Card, ErrorBanner, Page, PageHeader, PageIntro, SkeletonRows } from '../../ui/display';
import { Icon } from '../../ui/icons';
import { DisabledHint, useToast } from '../../ui/overlay';
import { useProfile } from '../shell/context';
import { FieldControl, FieldRow } from './fields';
import styles from './config.module.css';

const INHERITED_GROUPS = [
  { section: 'importance', title: 'Now & importance', note: 'priorities note, urgency thresholds, zone and assessment worker' },
  { section: 'rerank', title: 'Reranking', note: 'retrieval defaults · profiles may override any of them' },
  { section: 'wiki', title: 'Wiki', note: 'disabled by default · queue, batch and inference deadlines' },
  { section: 'sleep', title: 'Sleep', note: 'automatic sleep, budget, idle and graph batching' },
  { section: 'traces', title: 'Execution traces', note: 'capture, spool, drain thresholds, recipe extraction' }
];

type Draft = Record<string, string | null>;

export function GlobalConfigPage() {
  const profile = useProfile();
  const client = useQueryClient();
  const toast = useToast();
  const status = useStatus();
  const config = useQuery({ queryKey: qk.globalConfig, queryFn: ({ signal }) => globalConfig(signal) });
  const [draft, setDraft] = useState<Draft>({});
  const [openGroup, setOpenGroup] = useState<string | null>(null);
  const [restarting, setRestarting] = useState(false);

  const entries = config.data?.entries ?? [];
  const byKey = useMemo(() => new Map(entries.map(e => [e.key, e])), [entries]);
  useEffect(() => { setDraft({}); }, [config.data]);

  /** What the page shows for a key: the unsaved edit, else the file, else the running value. */
  const current = (key: string): string => {
    if (key in draft) return draft[key] ?? '';
    const e = byKey.get(key);
    return e?.['file-value'] ?? e?.value ?? e?.['default-value'] ?? '';
  };
  const edit = (key: string, value: unknown) => setDraft(d => {
    const e = byKey.get(key);
    const original = e?.['file-value'] ?? e?.value ?? e?.['default-value'] ?? '';
    const next = { ...d };
    if (String(value ?? '') === original) delete next[key];
    else next[key] = value === null ? null : String(value);
    return next;
  });

  const pending = entries.filter(e => e['restart-pending']).length;
  const restartSupported = status.data?.restart?.supported ?? false;
  const restartHint = status.data?.dockerMode
    ? 'Save your changes, then run `docker compose restart daemon` from the Compose directory.'
    : `Run ${config.data?.restartCommand ?? 'pieria daemon restart'} from a terminal to apply the changes.`;

  const restart = useMutation({
    mutationFn: async () => {
      setRestarting(true);
      try {
        await restartDaemon(false);
      } catch (e) {
        if (e instanceof ApiError && e.status === 409 && /task/.test(e.message) && confirm(`${e.message}\n\nRestart anyway?`)) await restartDaemon(true);
        else throw e;
      }
      await new Promise(r => setTimeout(r, 1500));
      for (let i = 0; i < 40; i++) {
        try { if ((await daemonHealth()).status) return; } catch { /* still down */ }
        await new Promise(r => setTimeout(r, 1000));
      }
      throw new Error('The daemon did not come back within 40 seconds. Check `pieria daemon status`.');
    },
    onSuccess: () => { toast.show('Daemon restarted', 'Saved settings are now in effect.'); client.invalidateQueries(); },
    onError: e => toast.show('Restart did not complete', errorMessage(e), 'error'),
    onSettled: () => setRestarting(false)
  });

  const save = useMutation({
    mutationFn: (andRestart: boolean) => saveGlobalConfig(draft).then(result => ({ result, andRestart })),
    onSuccess: ({ result, andRestart }) => {
      client.invalidateQueries({ queryKey: qk.globalConfig });
      toast.show('Saved to pieria.properties', `${plural(result['restart-required'].length, 'change')} take effect after a restart.`);
      if (andRestart) restart.mutate();
    }
  });

  const changes = Object.keys(draft).length;
  const sectionEntries = (section: string) => entries.filter(e => e.section === section);
  const field = (e: GlobalConfigEntry) => ({ ...e, scope: 'global' as const });
  const row = (e: GlobalConfigEntry) => (
    <FieldRow key={e.key} field={field(e)}
      marker={e.provenance === 'set' ? <span aria-label="set in file" title="Set in file" className={styles.setDot} /> : null}
      status={e['restart-pending'] && !(e.key in draft) ? <span className={styles.overriddenNote}>restart pending</span> : undefined}
      control={<FieldControl field={field(e)} value={current(e.key)} inherited={e.provenance !== 'set' && !(e.key in draft)} onChange={v => edit(e.key, v)} />} />
  );

  if (config.isPending) return <Page><SkeletonRows rows={6} height={80} /></Page>;
  if (config.isError) return <Page><ErrorBanner error={config.error} /></Page>;

  return (
    <Page>
      <PageHeader crumb="Daemon / Settings" title="Global config"
        meta={(
          <PageIntro>
            Process-wide settings, bound when the daemon starts. Every profile inherits the retrieval, ingestion and wiki
            defaults here and can override them in <Link to={profileUrl(profile, 'config')}>Profile config</Link>.
          </PageIntro>
        )}
        actions={(
          <span className={styles.writtenTo}>
            <span>Written to</span>
            <code>{config.data.configFile}</code>
          </span>
        )} />

      <div className={styles.legend}>
        <span><span aria-hidden="true" className={styles.legendRestart} />Restart — applies after the daemon restarts</span>
        <span><Icon name="lock" size={12} strokeWidth={2.4} />Locked — fixed when the store was created</span>
        <span><span aria-hidden="true" className={styles.setDot} />Set in file · others are defaults</span>
      </div>

      {pending > 0 && changes === 0 && (
        <div role="status" className={styles.pendingBanner}>
          <strong>{plural(pending, 'saved change')} waiting for a restart.</strong>
          <span className={styles.grow} />
          {restartSupported
            ? <Button variant="primary" disabled={restarting} onClick={() => restart.mutate()}>{restarting ? 'Restarting…' : 'Restart now'}</Button>
            : <code>{config.data.restartCommand}</code>}
        </div>
      )}

      <Card className={styles.groupCard} aria-labelledby="models-h">
        <div className={styles.modelsHead}>
          <h2 id="models-h">Models</h2>
          <span className={styles.muted}>Providers and the small, big and embedding slots are saved in the daemon, not in this file.</span>
          <span className={styles.grow} />
          <LinkButton to={profileUrl(profile, 'models')}>Providers and model slots</LinkButton>
        </div>
        {sectionEntries('models').map(row)}
      </Card>

      <div className={styles.twoUp}>
        <Card className={styles.groupCard}>
          <h2>Throughput</h2>
          {sectionEntries('throughput').map(row)}
        </Card>
        <Card className={styles.groupCard}>
          <h2>Observability &amp; daemon</h2>
          {sectionEntries('observability').map(row)}
          {sectionEntries('daemon').map(row)}
        </Card>
      </div>

      <div className={styles.stack}>
        <span className={styles.sectionLabel}>Defaults every profile inherits</span>
        {INHERITED_GROUPS.map(group => {
          const list = sectionEntries(group.section);
          const isOpen = openGroup === group.section;
          const set = list.filter(e => e.provenance === 'set').length;
          return (
            <div key={group.section} className={styles.stack}>
              <button type="button" aria-expanded={isOpen} className={styles.collapsed} onClick={() => setOpenGroup(isOpen ? null : group.section)}>
                <span aria-hidden="true" className={cx(styles.caret, isOpen && styles.caretOpen)}>›</span>
                <span className={styles.collapsedTitle}>{group.title}</span>
                <span className={styles.collapsedSummary}>{plural(list.length, 'field')} · {group.note}</span>
                <span className={styles.grow} />
                <span className={set ? styles.overriddenNote : styles.inheritedNote}>{set ? `${set} set in file` : 'defaults'}</span>
              </button>
              {isOpen && <Card className={styles.groupCard}>{list.map(row)}</Card>}
            </div>
          );
        })}
      </div>

      <section aria-labelledby="storage-h" className={styles.storage}>
        <div className={styles.storageHead}>
          <Icon name="lock" size={14} strokeWidth={2.2} />
          <h2 id="storage-h">Storage</h2>
          <span>Locked. Changing these means a new store and re-embedding every memory.</span>
        </div>
        <dl>
          {sectionEntries('storage').map(e => (
            <div key={e.key}>
              <dt>{e.label}</dt>
              <dd className="mono">{e.value || e['default-value'] || '—'}</dd>
            </div>
          ))}
        </dl>
      </section>

      {changes > 0 && (
        <div role="status" className={styles.dirtyBar}>
          <strong>{plural(changes, 'change')} {changes === 1 ? 'needs' : 'need'} a restart</strong>
          <span>Saved to pieria.properties; the daemon picks them up after a restart.</span>
          {save.error && <span className={styles.fieldError}>{errorMessage(save.error)}</span>}
          <span className={styles.grow} />
          <Button size="lg" onClick={() => setDraft({})}>Discard</Button>
          <Button size="lg" variant="accent" disabled={save.isPending} onClick={() => save.mutate(false)}>Save only</Button>
          {restartSupported
            ? <Button size="lg" variant="primary" disabled={save.isPending || restarting} onClick={() => save.mutate(true)}>Save &amp; restart</Button>
            : <DisabledHint reason={restartHint}><Button size="lg" variant="primary" disabled>Save &amp; restart</Button></DisabledHint>}
        </div>
      )}
    </Page>
  );
}
