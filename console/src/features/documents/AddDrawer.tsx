import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { Link } from 'react-router';
import { errorMessage } from '../../api/client';
import { MAX_DROP_FILES, addFiles, addLink, addText, documentUrl } from '../../api/documents';
import type { AddedDocument } from '../../api/documents';
import { qk, useDocumentFormats } from '../../api/queries';
import { dayMonth, plural } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button, Checkbox, IconButton, TextArea, TextInput } from '../../ui/controls';
import { Drawer } from '../../ui/overlay';
import styles from './documents.module.css';

interface Item {
  key: number;
  name: string;
  state: 'reading' | 'queued' | 'duplicate' | 'failed';
  documentId?: string;
  addedAt?: string;
  message?: string;
}

interface AddDrawerProps {
  profile: string;
  /** Files dropped on the window; each new array is added once. */
  initialFiles?: File[];
  onClose: () => void;
}

export function AddDrawer({ profile, initialFiles, onClose }: AddDrawerProps) {
  const client = useQueryClient();
  const formats = useDocumentFormats();
  const picker = useRef<HTMLInputElement>(null);
  const nextKey = useRef(0);
  const handled = useRef<File[] | undefined>(undefined);
  const [items, setItems] = useState<Item[]>([]);
  const [staged, setStaged] = useState<{ key: number; file: File }[]>([]);
  const [own, setOwn] = useState(false);
  const [url, setUrl] = useState('');
  const [text, setText] = useState('');
  const [title, setTitle] = useState('');

  // The switch is not offered while only a link is being typed, but its value is kept for files and text.
  const linkOnly = url.trim() !== '' && text.trim() === '';

  const extensions = (formats.data ?? []).flatMap(f => f.extensions.map(e => (e.startsWith('.') ? e : `.${e}`)));
  const formatLine = (formats.data ?? []).map(f => f.displayName).join(' · ');

  const patch = (keys: number[], change: (item: Item) => Item) =>
    setItems(all => all.map(item => (keys.includes(item.key) ? change(item) : item)));

  const start = (names: string[]): Item[] => {
    const created = names.map(name => ({ key: nextKey.current++, name, state: 'reading' as const }));
    setItems(all => [...created, ...all]);
    return created;
  };

  const settle = (created: Item[], result: AddedDocument[]) => {
    created.forEach((item, i) => {
      const r = result[i];
      if (!r) return;
      patch([item.key], it => (r.status === 'duplicate'
        ? { ...it, state: 'duplicate', documentId: r.documentId, addedAt: r.addedAt }
        : { ...it, state: 'queued', documentId: r.documentId }));
    });
    void client.invalidateQueries({ queryKey: qk.documents(profile) });
  };

  const fail = (created: Item[], error: unknown) => {
    const message = errorMessage(error);
    patch(created.map(i => i.key), it => ({ ...it, state: 'failed', message }));
  };

  const stage = (files: File[]) =>
    setStaged(all => [...all, ...files.map(file => ({ key: nextKey.current++, file }))]);

  const submitStaged = () => {
    const files = staged.map(s => s.file);
    setStaged([]);
    void submitFiles(files, own);
  };

  const submitFiles = async (files: File[], asOwn: boolean) => {
    const rows = start(files.map(f => f.name));
    for (let from = 0; from < files.length; from += MAX_DROP_FILES) {
      const batch = rows.slice(from, from + MAX_DROP_FILES);
      try {
        settle(batch, await addFiles(profile, files.slice(from, from + MAX_DROP_FILES), asOwn));
      } catch (error) {
        fail(batch, error);
      }
    }
  };

  useEffect(() => {
    if (!initialFiles?.length || handled.current === initialFiles) return;
    handled.current = initialFiles;
    stage(initialFiles);
  }, [initialFiles]);

  const submitLink = async (event: FormEvent) => {
    event.preventDefault();
    const value = url.trim();
    if (!value) return;
    setUrl('');
    const rows = start([value]);
    try { settle(rows, await addLink(profile, value)); } catch (error) { fail(rows, error); }
  };

  const submitText = async (event: FormEvent) => {
    event.preventDefault();
    if (!text.trim()) return;
    const label = title.trim() || 'Pasted text';
    const body = text;
    setText('');
    setTitle('');
    const rows = start([label]);
    try { settle(rows, await addText(profile, body, title.trim() || null, own)); } catch (error) { fail(rows, error); }
  };

  const chosen = (list: FileList | null) => {
    const files = Array.from(list ?? []);
    if (picker.current) picker.current.value = '';
    if (files.length) stage(files);
  };

  return (
    <Drawer title={`Add to "${profile}"`} onClose={onClose}>
      <div className={styles.head}>
        <h1>Add to “<strong>{profile}</strong>”</h1>
        <IconButton icon="close" label="Close" onClick={onClose} />
      </div>

      <div className={styles.body}>
        <div className={styles.zone}>
          <span>Drop documents, spreadsheets, slides, e-books or text files</span>
          <span>or</span>
          <input ref={picker} type="file" multiple accept={extensions.join(',')} className={styles.hiddenInput}
            aria-label="Choose files" data-testid="file-input" onChange={e => chosen(e.target.files)} />
          <Button onClick={() => picker.current?.click()}>Choose files</Button>
          {formatLine && <span className={styles.zoneFormats}>{formatLine}</span>}
        </div>

        <form className={styles.row} onSubmit={submitLink}>
          <label htmlFor="add-link">Link</label>
          <TextInput id="add-link" type="text" inputMode="url" value={url} placeholder="https://…" onChange={e => setUrl(e.target.value)} />
          <Button type="submit" disabled={!url.trim()}>Add link</Button>
        </form>

        <form className={`${styles.row} ${styles.textRow}`} onSubmit={submitText}>
          <label htmlFor="add-text">Text</label>
          <div className={styles.textStack}>
            <TextArea id="add-text" rows={4} value={text} placeholder="paste here…" onChange={e => setText(e.target.value)} />
            <div className={styles.textFoot}>
              <TextInput aria-label="Title" value={title} placeholder="title (optional)" onChange={e => setTitle(e.target.value)} />
              <Button type="submit" disabled={!text.trim()}>Add text</Button>
            </div>
          </div>
        </form>

        {!linkOnly && (
          <div className={styles.own}>
            <Checkbox checked={own} onChange={setOwn}>These are my own notes</Checkbox>
            <span className={styles.help}>
              Off: treated as outside content — facts and events only, never tasks or instructions. (Not available for links.)
            </span>
          </div>
        )}

        {staged.length > 0 && (
          <div className={styles.staged}>
            <ul className={styles.items} aria-label="Files to add">
              {staged.map(({ key, file }) => (
                <li key={key} className={styles.item}>
                  <span className={styles.itemName}>{file.name}</span>
                  <IconButton icon="close" label={`Remove ${file.name}`} bare onClick={() => setStaged(all => all.filter(s => s.key !== key))} />
                </li>
              ))}
            </ul>
            <Button variant="primary" onClick={submitStaged}>Add {plural(staged.length, 'file')}</Button>
          </div>
        )}

        {items.length > 0 && (
          <ul className={styles.items} aria-label="Added items">
            {items.map(item => (
              <li key={item.key} className={styles.item}>
                <span className={styles.itemName}>{item.name}</span>
                <span className={`${styles.itemState} ${item.state === 'failed' ? styles.itemFailed : ''}`}>
                  {item.state === 'reading' && 'reading…'}
                  {item.state === 'queued' && 'queued'}
                  {item.state === 'duplicate' && item.documentId && (
                    <Link to={documentUrl(profile, item.documentId)} onClick={onClose}>already added on {dayMonth(item.addedAt)} ↗</Link>
                  )}
                  {item.state === 'failed' && item.message}
                </span>
              </li>
            ))}
          </ul>
        )}
      </div>

      <div className={styles.foot}>
        <Link to={profileUrl(profile, 'memories/new')} onClick={onClose}>Add a single memory instead →</Link>
      </div>
    </Drawer>
  );
}
