import { useState, type FormEvent } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { errorMessage } from '../../api/client';
import { attachFolder, codeRepositories, detachFolder, memoryFolders } from '../../api/freshness';
import { qk } from '../../api/queries';
import type { Memory } from '../../api/types';
import { Button, Select, TextInput } from '../../ui/controls';
import { ErrorBanner, SectionLabel } from '../../ui/display';
import { Dialog, useToast } from '../../ui/overlay';
import styles from './freshness.module.css';

/** The folders whose work a memory matters to. It renders nothing in a space that never scanned code. */
export function MemoryFolders({ profile, memory, revisionId, at }: {
  profile: string; memory: Memory; revisionId: string | null; at: { asOf: string | null; knownAsOf: string | null };
}) {
  const client = useQueryClient();
  const toast = useToast();
  const [adding, setAdding] = useState(false);
  const eligible = memory.type !== 'cluster';
  const found = useQuery({
    queryKey: qk.folders(profile, memory.id, at), queryFn: ({ signal }) => memoryFolders(profile, memory.id, at, signal), enabled: eligible, retry: false
  });
  const scanned = useQuery({
    queryKey: qk.repositories(profile), queryFn: ({ signal }) => codeRepositories(profile, signal), enabled: eligible, retry: false
  });
  const remove = useMutation({
    mutationFn: (id: string) => detachFolder(profile, id),
    onSuccess: () => {
      toast.show('Folder removed', 'The memory is unchanged.');
      client.invalidateQueries({ queryKey: ['profile'] });
    }
  });
  const folders = found.data?.folders ?? [];
  const repositories = scanned.data?.repositories ?? [];
  const canAdd = Boolean(revisionId) && repositories.length > 0;
  if (!eligible || (folders.length === 0 && !canAdd)) return null;
  const readOnly = Boolean(at.asOf || at.knownAsOf);
  return (
    <section className={styles.block} aria-label="Matters in">
      {folders.length > 0 && <SectionLabel>Matters in</SectionLabel>}
      {folders.map(folder => (
        <div key={folder.id} className={styles.line}>
          <span className={styles.kind}>Folder</span>
          <span className={styles.label}>
            {folder.path}
            {repositories.length > 1 && ` in ${repositories.find(r => r.repositoryId === folder.repositoryId)?.root ?? folder.repositoryId}`}
          </span>
          {!readOnly && (
            <Button size="sm" variant="ghost" aria-label={`Remove folder ${folder.path}`} disabled={remove.isPending} onClick={() => remove.mutate(folder.id)}>
              Remove
            </Button>
          )}
        </div>
      ))}
      {remove.error && <ErrorBanner>{errorMessage(remove.error)}</ErrorBanner>}
      {canAdd && <div><Button size="sm" variant="ghost" onClick={() => setAdding(true)}>Add a folder this matters in…</Button></div>}
      {adding && revisionId && (
        <FolderDialog profile={profile} memory={memory} revisionId={revisionId} repositories={repositories} onClose={() => setAdding(false)} />
      )}
    </section>
  );
}

function FolderDialog({ profile, memory, revisionId, repositories, onClose }: {
  profile: string; memory: Memory; revisionId: string; repositories: { repositoryId: string; root: string }[]; onClose: () => void;
}) {
  const client = useQueryClient();
  const toast = useToast();
  const [path, setPath] = useState('');
  const [repositoryId, setRepositoryId] = useState(repositories[0]!.repositoryId);
  // People paste folders with the slashes a shell adds.
  const folder = path.trim().replace(/^\.\//, '').replace(/\/+$/, '');
  const attach = useMutation({
    mutationFn: () => attachFolder(profile, memory.id, { revisionId, path: folder, repositoryId }),
    onSuccess: () => {
      toast.show('Folder added', 'Agents that ask about files in it get this memory.');
      client.invalidateQueries({ queryKey: ['profile'] });
      onClose();
    }
  });
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (folder && !attach.isPending) attach.mutate();
  };
  return (
    <Dialog title="Where does this matter?" onClose={onClose}
      footer={(
        <>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" disabled={!folder || attach.isPending} onClick={() => attach.mutate()}>Add folder</Button>
        </>
      )}>
      <p className={styles.hint}>An agent that asks about any file in this folder gets this memory. For one file, add what the memory depends on instead.</p>
      <p className={styles.excerpt}>{memory.content}</p>
      <form className={styles.block} onSubmit={submit}>
        {repositories.length > 1 && (
          <Select aria-label="Checkout" value={repositoryId} onChange={event => setRepositoryId(event.target.value)}>
            {repositories.map(r => <option key={r.repositoryId} value={r.repositoryId}>{r.root}</option>)}
          </Select>
        )}
        <TextInput aria-label="Folder" placeholder="modules/daemon/src" value={path} onChange={event => setPath(event.target.value)} autoFocus />
      </form>
      {attach.error && <ErrorBanner>{errorMessage(attach.error)}</ErrorBanner>}
    </Dialog>
  );
}
