import { useEffect, useState } from 'react';
import { useMutation, useQuery } from '@tanstack/react-query';
import { Link } from 'react-router';
import { ApiError } from '../../api/client';
import { expandContext, MAX_CONTEXT_BUDGET, type ContextPiece, type ContextResponse } from '../../api/context';
import { qk, useDocumentFormats } from '../../api/queries';
import { confirmDelivery, reportUsage } from '../../api/usage';
import { integer, plural, shortId } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button } from '../../ui/controls';
import { Card, CardHeader, ErrorBanner, SkeletonRows } from '../../ui/display';
import { Dialog, useToast } from '../../ui/overlay';
import { CitationChip } from '../documents/CitationChip';
import styles from './recall.module.css';

export function ContextPreview({ result, expanded = false }: { result: ContextResponse; expanded?: boolean }) {
  const toast = useToast();
  const { text, tokens, tokenBudget, tokenizer, pieces } = result;
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(text);
      toast.show(expanded ? 'Piece copied' : 'Context copied');
    } catch {
      toast.show('Clipboard unavailable', 'Select the preview text and copy it manually.', 'error');
    }
  };

  return (
    <Card aria-label={expanded ? 'Piece preview' : 'Context preview'}>
      <CardHeader title={expanded ? 'Expanded piece' : 'Agent context'} sub={tokenizer}
        actions={text && <Button size="sm" icon="copy" onClick={copy}>{expanded ? 'Copy piece' : 'Copy context'}</Button>} />
      <div className={styles.usage}>
        <progress aria-label="Tokens used" max={tokenBudget} value={tokens} />
        <span>{integer(tokens)} / {integer(tokenBudget)} tokens</span>
      </div>
      {pieces.length === 0 && <p className={styles.hint}>{result.omissions.length
        ? 'No whole piece fit. Open an omitted piece or try a larger budget.'
        : 'No memory matched this question.'}</p>}
      {/* The daemon counts this whole string, including warnings, whitespace and continuation handles. */}
      {text && <pre className={styles.preview} tabIndex={0}>{text}</pre>}
    </Card>
  );
}

function PieceDetails({ piece }: { piece: ContextPiece }) {
  const formats = useDocumentFormats(Boolean(piece.citation));
  return (
    <div className={styles.evidenceMeta}>
      <span className={styles.owner}>{piece.owner}</span>
      <span className={styles.origin}>{piece.reason}</span>
      {piece.citation && <CitationChip citation={piece.citation} profile={piece.owner} formats={formats.data} />}
    </div>
  );
}

export function ContextEvidence({ profile, result }: { profile: string; result: ContextResponse }) {
  const [handle, setHandle] = useState<string>();
  const { pieces, omissions, omissionsTruncated } = result;
  const receipt = result.measured ? result.deliveryId : undefined;
  const { mutate: confirm, isSuccess: confirmed } = useMutation({ mutationFn: (id: string) => confirmDelivery(profile, id) });
  // The text is on screen now, which is what a confirmed delivery means.
  useEffect(() => { if (receipt) confirm(receipt); }, [receipt, confirm]);
  if (!pieces.length && !omissions.length) return null;

  const row = (item: ContextPiece | ContextResponse['omissions'][number], index: number) => {
    const included = 'owner' in item;
    return (
      <div className={styles.piece} key={item.handle}>
        <div className={styles.pieceRow}>
          <code title={item.handle}>{shortId(item.handle)}…</code>
          <span>{plural(item.tokens, 'token')}</span>
          <Button size="sm" aria-label={`Open ${included ? 'included' : 'omitted'} piece ${index + 1}`}
            onClick={() => setHandle(item.handle)}>Open</Button>
          {included && receipt && confirmed && <UsedButton profile={profile} receipt={receipt} handle={item.handle} index={index} />}
        </div>
        {included ? <PieceDetails piece={item} /> : (
          <span className={styles.hint}>{item.reason === 'budget' ? 'Over budget' : item.reason === 'duplicate' ? 'Duplicate' : item.reason}</span>
        )}
      </div>
    );
  };

  return (
    <Card aria-label="Context evidence">
      <CardHeader title="Evidence" sub={`${integer(pieces.length)} included`} />
      {pieces.length > 0 && <div className={styles.pieceList}>{pieces.map(row)}</div>}
      {omissions.length > 0 && (
        <details className={styles.omissions} open={pieces.length === 0}>
          <summary>{integer(omissions.length)}{omissionsTruncated && '+'} omitted</summary>
          {omissionsTruncated && <p className={styles.hint}>Only the first {omissions.length} omissions are listed.</p>}
          <div className={styles.pieceList}>{omissions.map(row)}</div>
        </details>
      )}
      <p className={styles.hint}>Open a piece to check nearby passages. Handles expire after 15 minutes.</p>
      {handle && <Expansion profile={profile} handle={handle} budget={result.tokenBudget} onClose={() => setHandle(undefined)} />}
    </Card>
  );
}

function UsedButton({ profile, receipt, handle, index }: { profile: string; receipt: string; handle: string; index: number }) {
  const toast = useToast();
  const report = useMutation({
    mutationFn: () => reportUsage(profile, receipt, handle, 'applied'),
    onError: error => toast.show('Could not report this', error instanceof ApiError && error.status === 404
      ? 'The answer is too old or the memory is gone. Ask again.' : error.message, 'error')
  });
  return (
    <Button size="sm" disabled={report.isPending || report.isSuccess} aria-label={`I used piece ${index + 1}`}
      onClick={() => report.mutate()}>{report.isSuccess ? 'Marked as used' : 'I used this'}</Button>
  );
}

function Expansion({ profile, handle, budget, onClose }: {
  profile: string; handle: string; budget: number; onClose: () => void;
}) {
  const [current, setCurrent] = useState(handle);
  const [tokenBudget, setTokenBudget] = useState(budget);
  const { data, error, isPending } = useQuery({
    queryKey: [...qk.profile(profile), 'context-expand', current, tokenBudget],
    queryFn: ({ signal }) => expandContext(profile, current, tokenBudget, signal),
    retry: false, gcTime: 0, staleTime: Infinity
  });
  return (
    <Dialog title="Source passage" onClose={onClose} className={styles.expansion}
      footer={data?.omissions.length ? data.omissions.map(item => (
        <Button key={item.handle} onClick={() => { setCurrent(item.handle); setTokenBudget(budget); }}>
          {item.reason === 'previous' ? 'Previous' : 'Next'} · {plural(item.tokens, 'token')}
        </Button>
      )) : undefined}>
      {isPending && <SkeletonRows rows={3} />}
      {error && <ExpansionError error={error} retry={setTokenBudget} />}
      {data && <>
        {data.pieces.map(piece => <PieceDetails key={piece.handle} piece={piece} />)}
        <ContextPreview result={data} expanded />
      </>}
    </Dialog>
  );
}

function ExpansionError({ error, retry }: { error: Error; retry: (budget: number) => void }) {
  if (error instanceof ApiError && (error.status === 404 || error.status === 410)) {
    return <ErrorBanner>This piece is {error.status === 410 ? 'expired' : 'unavailable'}. Close this window and ask again to refresh the context.</ErrorBanner>;
  }
  if (error instanceof ApiError && error.status === 422) {
    const body = error.body as { minimumBudget?: number; original?: string } | undefined;
    const minimum = body?.minimumBudget;
    const original = body?.original?.match(/^\/v1\/profiles\/([^/]+)\/memories\/([^/]+)$/);
    return <>
      <ErrorBanner error={error} />
      {minimum && minimum <= MAX_CONTEXT_BUDGET && (
        <Button onClick={() => retry(minimum)}>Open with {integer(minimum)} tokens</Button>
      )}
      {original && <Link to={profileUrl(original[1], `memories/${encodeURIComponent(original[2])}`)}>Open original memory</Link>}
    </>;
  }
  return <ErrorBanner error={error} />;
}
