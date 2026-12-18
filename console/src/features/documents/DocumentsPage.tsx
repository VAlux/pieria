import { useEffect, useState } from 'react';
import { Link } from 'react-router';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { documentUrl, forgetDocument, listDocuments, originalUrl, retryDocument, updateDocument, type DocumentSummary } from '../../api/documents';
import { qk } from '../../api/queries';
import { listTasks, type TaskSummary } from '../../api/tasks';
import { dateShort, plural } from '../../lib/format';
import { mod } from '../../lib/hotkeys';
import { Button, Kbd } from '../../ui/controls';
import { Badge, Card, EmptyState, ErrorBanner, Page, PageHeader, ProgressLane, SkeletonRows } from '../../ui/display';
import { Dialog, useToast } from '../../ui/overlay';
import { SynthesisSwitch } from '../../ui/SynthesisSwitch';
import { errorMessage } from '../../api/client';
import { useProfile } from '../shell/context';
import { FormatIcon } from './FormatIcon';
import { safeHttpUrl } from './safeHttpUrl';
import styles from './documents.module.css';

const PAGE_SIZE = 50;
const IN_FLIGHT = ['queued', 'reading', 'ingesting'];

/** Forgetting or retrying changes the list, the document's view and every citation chip that names it. */
function useRefresh(profile: string) {
  const client = useQueryClient();
  return (id: string) => {
    void client.invalidateQueries({ queryKey: qk.documents(profile) });
    void client.invalidateQueries({ queryKey: qk.document(profile, id) });
    void client.invalidateQueries({ queryKey: qk.documentSummary(profile, id) });
  };
}

function ForgetDialog({ profile, document, onClose }: { profile: string; document: DocumentSummary; onClose: () => void }) {
  const refresh = useRefresh(profile);
  const forget = useMutation({
    mutationFn: () => forgetDocument(profile, document.id),
    onSuccess: () => { refresh(document.id); onClose(); }
  });
  return (
    <Dialog title="Forget document" onClose={onClose}
      footer={<>
        <Button onClick={onClose}>Cancel</Button>
        <Button variant="danger" disabled={forget.isPending} onClick={() => forget.mutate()}>Forget</Button>
      </>}>
      <p className={styles.dialogCopy}>
        Forget {document.title}? Its {plural(document.memoryCount, 'memory', 'memories')} go with it.
      </p>
      {forget.isError && <ErrorBanner>{errorMessage(forget.error)}</ErrorBanner>}
    </Dialog>
  );
}

function Progress({ task }: { task: TaskSummary | undefined }) {
  const lane = task?.lanes.find(l => l.state === 'RUNNING') ?? task?.lanes[0];
  if (!lane) return null;
  return <ProgressLane name={lane.name} phase={lane.phase} done={lane.done} total={lane.total} state={lane.state} />;
}

interface RowProps {
  profile: string;
  document: DocumentSummary;
  task: TaskSummary | undefined;
  onForget: () => void;
}

function DocumentRow({ profile, document, task, onForget }: RowProps) {
  const toast = useToast();
  const refresh = useRefresh(profile);
  const retry = useMutation({
    mutationFn: () => retryDocument(profile, document.id),
    onSuccess: () => refresh(document.id),
    onError: error => toast.show('Could not retry', errorMessage(error), 'error')
  });
  const client = useQueryClient();
  const synthesis = useMutation({
    mutationFn: (value: boolean) => updateDocument(profile, document.id, { synthesis: value }),
    onSuccess: updated => {
      client.setQueriesData<{ items: DocumentSummary[]; total: number }>({ queryKey: qk.documents(profile) }, old =>
        old && Array.isArray(old.items) ? { ...old, items: old.items.map(d => d.id === updated.id ? updated : d) } : old);
      refresh(document.id);
    },
    onError: error => toast.show('Could not save', errorMessage(error), 'error')
  });
  const live = safeHttpUrl(document.url);
  const failed = document.status === 'failed';
  return (
    <li className={styles.docRow}>
      <FormatIcon format={document.format} name={document.formatName} />
      <div className={styles.docMain}>
        <div className={styles.docTitle}>
          <Link to={documentUrl(profile, document.id)}>{document.title}</Link>
          <Badge tone={document.trust === 'own' ? 'ok' : 'neutral'} sans>{document.trust === 'own' ? 'own notes' : 'outside'}</Badge>
          <Badge tone={failed ? 'fail' : document.status === 'ready' ? 'ok' : 'info'} sans>{document.status}</Badge>
        </div>
        <div className={styles.docMeta}>
          <span>{document.formatName}</span>
          <span>added {dateShort(document.addedAt)}</span>
          {document.status === 'ready' && <span>{plural(document.memoryCount, 'memory', 'memories')}</span>}
          {live && <span>{live}</span>}
        </div>
        {failed && document.error && <div className={styles.docFail}>{document.error}</div>}
        {document.status === 'ingesting' && <Progress task={task} />}
        {document.trust !== 'own' && (
          <SynthesisSwitch checked={document.synthesis} disabled={synthesis.isPending} onChange={value => synthesis.mutate(value)} />
        )}
      </div>
      <div className={styles.docActions}>
        {failed && <Button size="sm" icon="refresh" disabled={retry.isPending} onClick={() => retry.mutate()}>Retry</Button>}
        <a href={originalUrl(profile, document.id)} target="_blank" rel="noopener noreferrer">Open original</a>
        <Button size="sm" variant="danger" onClick={onForget}>Forget</Button>
      </div>
    </li>
  );
}

/** Every document added to the profile, with its status; polls while any is still being read. */
export function DocumentsPage() {
  const profile = useProfile();
  const [offset, setOffset] = useState(0);
  const [forgetting, setForgetting] = useState<DocumentSummary | null>(null);
  const documents = useQuery({
    queryKey: [...qk.documents(profile), offset],
    queryFn: ({ signal }) => listDocuments(profile, { limit: PAGE_SIZE, offset }, signal),
    refetchInterval: query => query.state.data?.items.some(d => IN_FLIGHT.includes(d.status)) ? 2000 : false
  });
  const items = documents.data?.items ?? [];
  const tracking = items.some(d => d.status === 'ingesting' && d.taskId);
  const tasks = useQuery({
    queryKey: qk.tasks(profile),
    queryFn: ({ signal }) => listTasks(profile, signal),
    enabled: tracking,
    refetchInterval: tracking ? 2000 : false
  });
  const total = documents.data?.total ?? 0;
  // Forgetting the last row of a later page leaves it empty: step back to the last page that has rows.
  useEffect(() => {
    if (documents.data && documents.data.items.length === 0 && offset > 0) {
      setOffset(Math.max(0, (Math.ceil(documents.data.total / PAGE_SIZE) - 1) * PAGE_SIZE));
    }
  }, [documents.data, offset]);

  return (
    <Page>
      <PageHeader crumb="Knowledge" title="Documents" />
      {documents.isError && <ErrorBanner error={documents.error} />}
      {documents.isPending ? <SkeletonRows rows={3} /> : items.length === 0 && total === 0 ? (
        <EmptyState title="No documents yet">
          To add a file, a link or pasted text, click <strong>+ Add</strong> near the top of the left sidebar or
          press <Kbd>{mod}U</Kbd>. You can also drop files anywhere on this window. What they say becomes memories you can recall.
        </EmptyState>
      ) : (
        <Card flush>
          <ul className={styles.list}>
            {items.map(d => (
              <DocumentRow key={d.id} profile={profile} document={d} task={tasks.data?.find(t => t.id === d.taskId)}
                onForget={() => setForgetting(d)} />
            ))}
          </ul>
          {total > PAGE_SIZE && (
            <div className={styles.pager}>
              <span>{offset + 1}–{Math.min(offset + PAGE_SIZE, total)} of {total}</span>
              <Button size="sm" disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - PAGE_SIZE))}>Previous</Button>
              <Button size="sm" disabled={offset + PAGE_SIZE >= total} onClick={() => setOffset(offset + PAGE_SIZE)}>Next</Button>
            </div>
          )}
        </Card>
      )}
      {forgetting && <ForgetDialog profile={profile} document={forgetting} onClose={() => setForgetting(null)} />}
    </Page>
  );
}
