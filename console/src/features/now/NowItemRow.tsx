import { useState } from 'react';
import { Link } from 'react-router';
import { useDocumentFormats } from '../../api/queries';
import { DisputedButton } from '../conflicts/ConflictDrawer';
import { CitationChip } from '../documents/CitationChip';
import type { AttentionPatch, Importance, NowItem } from '../../api/now';
import { generatedByLabel } from '../../api/models';
import { profileUrl } from '../../lib/routes';
import { Button, Segmented, Select, TextInput, cx } from '../../ui/controls';
import { Badge } from '../../ui/display';
import styles from './now.module.css';

type ImportanceChoice = Importance | 'model';
type DateKind = 'deadline' | 'scheduled' | 'none';

interface RowProps {
  item: NowItem;
  profile: string;
  multiSpace: boolean;
  busy: boolean;
  /** The past or future moment the screen is read at; null for now. */
  asOf?: string | null;
  onCorrect: (patch: AttentionPatch) => void;
}

/** One memory in a group: what it says, why it is here, and the inline corrections behind it. */
export function NowItemRow({ item, profile, multiSpace, busy, asOf, onCorrect }: RowProps) {
  const [open, setOpen] = useState(false);
  const formats = useDocumentFormats(Boolean(item.citation));
  return (
    <li className={cx(styles.row, item.dismissed && styles.dismissed)}>
      <button type="button" className={styles.rowButton} aria-expanded={open} onClick={() => setOpen(o => !o)}>
        <span aria-hidden="true" className={styles.caret}>{open ? '▾' : '▸'}</span>
        <span className={styles.content}>{item.content}</span>
        {item.urgency && <span className={cx(styles.urgency, item.urgent && styles.urgent)}>{item.urgency}</span>}
        {item.sourceLabel && <span className={styles.source}>{item.sourceLabel}</span>}
        {multiSpace && <Badge tone="neutral" sans>{item.profile}</Badge>}
        {item.pinned && <Badge tone="info" sans>pinned</Badge>}
        {item.dismissed && <Badge tone="neutral" sans>dismissed</Badge>}
        {item.reason && <span className={styles.reason}>why: {item.reason}
          {item.generatedBy && <span> · judged by {generatedByLabel(item.generatedBy)}</span>}</span>}
      </button>
      {item.disputed && <div className={styles.citation}><DisputedButton profile={item.profile || profile} memory={item.memoryId} at={{ asOf }} /></div>}
      {item.citation && <div className={styles.citation}><CitationChip citation={item.citation} profile={item.profile || profile} formats={formats.data} /></div>}
      {open && <Corrections item={item} profile={profile} busy={busy} onCorrect={onCorrect} />}
    </li>
  );
}

function Corrections({ item, profile, busy, onCorrect }: Omit<RowProps, 'multiSpace' | 'asOf'>) {
  const anchor = item.anchor;
  const [kind, setKind] = useState<DateKind>(anchor && anchor.kind !== 'none' ? anchor.kind : 'deadline');
  const [date, setDate] = useState(anchor?.status === 'resolved' && anchor.value ? anchor.value.slice(0, 10) : '');
  const importance: ImportanceChoice = item.importanceSetBy === 'person' ? item.importance : 'model';

  const saveDate = () => onCorrect({ anchor: kind === 'none' ? { kind: 'none' } : { kind, value: date } });

  return (
    <div className={styles.corrections}>
      <Segmented compact label="Importance" value={importance} className={styles.control}
        onChange={v => onCorrect({ importance: v === 'model' ? null : v })}
        options={[
          { value: 'high', label: 'High', disabled: busy },
          { value: 'normal', label: 'Normal', disabled: busy },
          { value: 'low', label: 'Low', disabled: busy },
          { value: 'model', label: "Model's", disabled: busy }
        ]} />
      <span className={styles.dateControl}>
        <label>
          <span className={styles.controlLabel}>Kind</span>
          <Select value={kind} onChange={e => setKind(e.target.value as DateKind)}>
            <option value="deadline">Deadline</option>
            <option value="scheduled">Scheduled</option>
            <option value="none">No date</option>
          </Select>
        </label>
        <label>
          <span className={styles.controlLabel}>Date</span>
          <TextInput type="date" mono value={date} disabled={kind === 'none'} onChange={e => setDate(e.target.value)} />
        </label>
        <Button size="sm" disabled={busy || (kind !== 'none' && !date)} onClick={saveDate}>Save date</Button>
        <Button size="sm" variant="ghost" disabled={busy} onClick={() => onCorrect({ anchor: null })}>Use model's date</Button>
      </span>
      <span className={styles.actions}>
        <Button size="sm" disabled={busy} onClick={() => onCorrect({ pinned: !item.pinned })}>{item.pinned ? 'Unpin' : 'Pin'}</Button>
        <Button size="sm" disabled={busy} onClick={() => onCorrect({ dismissed: !item.dismissed })}>{item.dismissed ? 'Restore' : 'Dismiss'}</Button>
        <Link className={styles.open} to={profileUrl(item.profile || profile, `memories/${encodeURIComponent(item.memoryId)}`)}>Open memory</Link>
      </span>
    </div>
  );
}
