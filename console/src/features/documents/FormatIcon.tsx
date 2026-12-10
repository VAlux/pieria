import { Icon, type IconName } from '../../ui/icons';

/** Icon per document format id; a format not listed here (a newer one) falls back to the generic file icon. */
const ICONS: Record<string, IconName> = {
  pdf: 'document', docx: 'document', odt: 'document', rtf: 'document', txt: 'document', md: 'document',
  xlsx: 'table', ods: 'table', csv: 'table', tsv: 'table',
  pptx: 'slides', odp: 'slides',
  html: 'global', epub: 'book'
};

export function formatIconName(format: string): IconName {
  return Object.hasOwn(ICONS, format) ? ICONS[format] : 'file';
}

export function FormatIcon({ format, name }: { format: string; name?: string }) {
  const icon = formatIconName(format);
  return (
    <span data-format-icon={icon} title={name ?? format} style={{ display: 'inline-flex', color: 'var(--text-3)' }}>
      <Icon name={icon} size={18} />
    </span>
  );
}
