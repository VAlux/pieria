import { useEffect, useRef } from 'react';
import { Link, useParams, useSearchParams } from 'react-router';
import { useQuery } from '@tanstack/react-query';
import { getDocument, originalUrl, type DocumentPart } from '../../api/documents';
import { ApiError } from '../../api/client';
import { qk, useMemorySearch } from '../../api/queries';
import { dateTime, plural } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Badge, Card, CardHeader, EmptyInline, ErrorBanner, Page, PageHeader, SkeletonRows, TypeChip } from '../../ui/display';
import { useProfile } from '../shell/context';
import { FormatIcon } from './FormatIcon';
import { safeHttpUrl } from './safeHttpUrl';
import styles from './documents.module.css';

function Part({ part, highlighted }: { part: DocumentPart; highlighted: boolean }) {
  const ref = useRef<HTMLElement>(null);
  useEffect(() => {
    if (highlighted) ref.current?.scrollIntoView({ block: 'start' });
  }, [highlighted]);
  return (
    <section ref={ref} id={`part-${part.idx}`} className={`${styles.part} ${highlighted ? styles.highlight : ''}`}>
      <h3>{part.label || `Part ${part.idx + 1}`}</h3>
      <pre>{part.text}</pre>
    </section>
  );
}

function DocumentMemories({ profile, documentId }: { profile: string; documentId: string }) {
  const memories = useMemorySearch(profile, { session: `doc:${documentId}`, limit: 50, sort: 'oldest' });
  const items = (memories.data?.items ?? []).flatMap(i => i.memory ? [i.memory] : []);
  return (
    <Card flush>
      <CardHeader title="Memories from this document" sub={memories.data ? String(memories.data.total) : undefined} />
      {memories.isError && <ErrorBanner error={memories.error} />}
      {memories.isPending ? <SkeletonRows rows={2} /> : items.length === 0 ? (
        <EmptyInline title="No memories came from this document yet." />
      ) : (
        <ul className={styles.memoryList}>
          {items.map(m => (
            <li key={m.id} className={styles.memoryItem}>
              <TypeChip type={m.type} />
              <Link to={profileUrl(profile, `memories/${encodeURIComponent(m.id)}`)}>{m.content}</Link>
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}

/** One document: its details, its parts in order, and the memories that came from it. */
export function DocumentView() {
  const profile = useProfile();
  const { documentId = '' } = useParams();
  const [params] = useSearchParams();
  const detail = useQuery({
    queryKey: qk.document(profile, documentId),
    queryFn: ({ signal }) => getDocument(profile, documentId, undefined, signal),
    retry: false
  });
  const requested = params.get('part');
  const target = requested !== null && /^\d+$/.test(requested) ? Number(requested) : null;

  if (detail.isPending) return <Page><SkeletonRows rows={4} /></Page>;
  if (detail.isError) {
    const gone = detail.error instanceof ApiError && detail.error.status === 404;
    return (
      <Page>
        <PageHeader crumb={<Link to={profileUrl(profile, 'documents')}>Documents</Link>} title="Document" />
        {gone ? <EmptyInline title="This document was removed." /> : <ErrorBanner error={detail.error} />}
      </Page>
    );
  }

  const { document, parts } = detail.data;
  const live = safeHttpUrl(document.url);
  const original = originalUrl(profile, document.id);
  return (
    <Page>
      <PageHeader crumb={<Link to={profileUrl(profile, 'documents')}>Documents</Link>}
        title={<><FormatIcon format={document.format} name={document.formatName} /> {document.title}</>}
        actions={<>
          <a href={original} target="_blank" rel="noopener noreferrer">Open original</a>
          <a href={original} download>Download</a>
        </>} />
      <div className={styles.facts}>
        <span>{document.formatName}</span>
        <Badge tone={document.trust === 'own' ? 'ok' : 'neutral'} sans>{document.trust === 'own' ? 'own notes' : 'outside'}</Badge>
        <span>{document.status}</span>
        <span>added {dateTime(document.addedAt)}</span>
        <span>{plural(document.partCount, 'part')}</span>
        <span>{plural(document.memoryCount, 'memory', 'memories')}</span>
        {live && <a href={live} target="_blank" rel="noopener noreferrer">{live}</a>}
      </div>
      {document.error && <ErrorBanner>{document.error}</ErrorBanner>}
      <div className={styles.parts}>
        {parts.map(p => <Part key={p.idx} part={p} highlighted={p.idx === target} />)}
      </div>
      <DocumentMemories profile={profile} documentId={document.id} />
    </Page>
  );
}
