import { useQuery } from '@tanstack/react-query';
import { Link } from 'react-router';
import { documentUrl, getDocument, originalUrl, type Citation, type DocumentFormat } from '../../api/documents';
import { ApiError } from '../../api/client';
import { qk } from '../../api/queries';
import styles from './documents.module.css';

interface Props {
  citation: Citation;
  profile: string;
  /** The installed formats, to know whether the original opens in the browser; may still be loading. */
  formats?: DocumentFormat[];
}

function pageOf(citation: Citation): number | null {
  const page = citation.locator?.page;
  return typeof page === 'number' && Number.isInteger(page) && page > 0 ? page : null;
}

function safeHttpUrl(url: string | null | undefined): string | null {
  if (!url) return null;
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:' ? parsed.href : null;
  } catch {
    return null;
  }
}

/** Where a memory came from: `📄 title · label`, linked to the document, with a way to open the original. */
export function CitationChip({ citation, profile, formats }: Props) {
  // Chips for one document share this request, which leaves out the part text; only a 404 means the document is gone.
  const document = useQuery({
    queryKey: qk.documentSummary(profile, citation.documentId),
    queryFn: ({ signal }) => getDocument(profile, citation.documentId, { parts: false }, signal),
    staleTime: 60_000,
    retry: false
  });
  const removed = document.error instanceof ApiError && document.error.status === 404;
  if (removed) {
    return <span className={`${styles.chip} ${styles.removed}`}>📄 {citation.title} · document removed</span>;
  }

  const label = citation.label ? ` · ${citation.label}` : '';
  const inline = formats?.find(f => f.id === citation.format)?.inlineViewable === true;
  const page = pageOf(citation);
  const live = safeHttpUrl(citation.url);
  return (
    <span className={styles.chip}>
      <Link to={documentUrl(profile, citation.documentId, citation.part)}>📄 {citation.title}{label}</Link>
      {live
        ? <a className={styles.original} href={live} target="_blank" rel="noopener noreferrer">open original</a>
        : inline && page !== null && (
          <a className={styles.original} href={`${originalUrl(profile, citation.documentId)}#page=${page}`} target="_blank" rel="noopener noreferrer">open original</a>
        )}
    </span>
  );
}
