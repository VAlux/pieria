import { useEffect, useMemo, useRef, useState } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useLocation, useNavigate, useParams } from 'react-router';
import { errorMessage } from '../../api/client';
import type { SlotRole } from '../../api/models';
import { qk } from '../../api/queries';
import { getTask } from '../../api/tasks';
import {
  buildWiki, searchWiki, wikiOverview, wikiPage, wikiStatus, writeWikiPage,
  type WikiCard, type WikiOverview, type WikiPage as WikiPageData, type WikiSection, type WikiStatus
} from '../../api/wiki';
import { plural } from '../../lib/format';
import { originLabel } from '../../lib/origin';
import { profileUrl } from '../../lib/routes';
import { Button, LinkButton, SearchField, cx } from '../../ui/controls';
import { EmptyState, ErrorBanner, Page, PageHeader, Pill, SectionLabel, Skeleton, TypeChip } from '../../ui/display';
import { CurationList } from './CurationList';
import { Markdown } from '../../ui/Markdown';
import { useToast } from '../../ui/overlay';
import { RegenerateWith } from '../models/provenance';
import { useProfile } from '../shell/context';
import { ConflictNoticeLine } from '../conflicts/ConflictDrawer';
import styles from './wiki.module.css';

const HOME = 'home';
/** A page that stays "writing" this many polls (about ten minutes) is left alone rather than polled forever. */
const MAX_WRITING_POLLS = 150;
/** A watched task still running after this many polls (about ten minutes) stops being followed. */
const MAX_TASK_POLLS = 300;

const STATE_LABEL: Record<WikiCard['article'], string> = {
  current: 'up to date', stale: 'out of date', absent: 'not written', writing: 'writing'
};

/** One task the page is following: a write for a page, or a build for the whole wiki. */
interface Watched {
  taskId: string;
  pageId: string | null;
}

export function WikiPage() {
  const profile = useProfile();
  const navigate = useNavigate();
  const client = useQueryClient();
  const toast = useToast();
  const pageId = useParams().pageId ?? HOME;
  const [watched, setWatched] = useState<Watched | null>(null);
  const [curation, setCuration] = useState(false);

  const overview = useQuery({ queryKey: qk.wikiOverview(profile), queryFn: ({ signal }) => wikiOverview(profile, signal) });
  const status = useQuery({ queryKey: qk.wikiStatus(profile), queryFn: ({ signal }) => wikiStatus(profile, signal), refetchInterval: 15_000 });

  const task = useQuery({
    queryKey: ['tasks', 'wiki-watch', watched?.taskId],
    queryFn: ({ signal }) => getTask(watched!.taskId, signal),
    enabled: Boolean(watched),
    refetchInterval: query => (query.state.status === 'error' || (query.state.data && query.state.data.status !== 'RUNNING') ? false : 2_000)
  });
  const taskStatus = task.data?.status;
  // A task that cannot be read (expired, daemon restarted) or never finishes is dropped instead of polled forever.
  const taskPolls = useRef(0);
  useEffect(() => {
    if (!watched) { taskPolls.current = 0; return; }
    if (task.isError) {
      client.invalidateQueries({ queryKey: ['profile', profile, 'wiki'] });
      setWatched(null);
    } else if (task.dataUpdatedAt && ++taskPolls.current >= MAX_TASK_POLLS) {
      setWatched(null);
    }
  }, [task.isError, task.dataUpdatedAt]); // eslint-disable-line react-hooks/exhaustive-deps
  useEffect(() => {
    if (!taskStatus || taskStatus === 'RUNNING') return;
    if (taskStatus === 'FAILED') toast.show('The wiki task failed', task.data?.errorMessage ?? 'See Background tasks for details.', 'error');
    client.invalidateQueries({ queryKey: ['profile', profile, 'wiki'] });
    client.invalidateQueries({ queryKey: ['tasks'] });
    setWatched(null);
  }, [taskStatus]); // eslint-disable-line react-hooks/exhaustive-deps

  const open = (id: string) => navigate(profileUrl(profile, id === HOME ? 'wiki' : `wiki/${encodeURIComponent(id)}`));
  const crumb = <>{profile} / Knowledge</>;

  if (overview.isError) return <Page><PageHeader crumb={crumb} title="Wiki" /><ErrorBanner error={overview.error} /></Page>;
  if (overview.data && !overview.data.enabled) {
    return (
      <Page>
        <PageHeader crumb={crumb} title="Wiki" />
        <EmptyState title="The wiki is off for this profile"
          actions={<LinkButton variant="primary" to={profileUrl(profile, 'config#section-wiki')}>Turn it on in Profile config</LinkButton>}>
          The wiki turns this profile's memories into an outline of pages, each with a cited article. Switch on “Enable profile wiki” in
          the profile's config; it then builds during sleep.
        </EmptyState>
      </Page>
    );
  }

  const data = overview.data;
  return (
    <Page className={styles.page}>
      <PageHeader crumb={crumb} title="Wiki" actions={<WikiSearch profile={profile} onOpen={open} />} />
      <Banner profile={profile} status={status.data} empty={Boolean(data) && data!.sections.length === 0}
        onBuild={taskId => setWatched({ taskId, pageId: null })} building={watched !== null && watched.pageId === null} />
      {data?.enabled && (
        <button type="button" className={styles.curationLink} aria-expanded={curation} onClick={() => setCuration(c => !c)}>
          Why these topics?
        </button>
      )}
      {curation && data?.enabled && <CurationList profile={profile} />}
      <div className={styles.layout}>
        <Outline profile={profile} overview={data} current={pageId} />
        <Article key={pageId} profile={profile} pageId={pageId}
          writingTask={watched !== null && watched.pageId === pageId && taskStatus !== 'FAILED'}
          onWrite={taskId => setWatched({ taskId, pageId })} onOpen={open} />
      </div>
    </Page>
  );
}

function Banner({ profile, status, empty, onBuild, building }: {
  profile: string; status: WikiStatus | undefined; empty: boolean; onBuild: (taskId: string) => void; building: boolean;
}) {
  const client = useQueryClient();
  const toast = useToast();
  const build = useMutation({
    mutationFn: () => buildWiki(profile),
    onSuccess: started => {
      toast.show('Wiki build started', 'Articles are written one at a time; follow it in Background tasks.');
      client.invalidateQueries({ queryKey: ['tasks'] });
      onBuild(started.taskId);
    },
    onError: e => toast.show('Could not start the build', errorMessage(e), 'error')
  });
  return (
    <section aria-label="Wiki status" className={styles.banner}>
      <div className={styles.bannerText}>
        {status
          ? <strong>{plural(status.pages, 'page')} · {status.current} current · {status.stale} stale{status.absent > 0 ? ` · ${status.absent} not written` : ''}</strong>
          : <Skeleton height={18} width={260} />}
        <span>
          {empty ? 'The wiki builds during sleep, or on demand: build it now to resolve the outline and write the first articles.'
            : 'It refreshes during sleep; build it now to write the missing and out-of-date articles.'}
        </span>
      </div>
      <Button variant="primary" disabled={build.isPending || building} onClick={() => build.mutate()}>
        {building ? 'Building…' : 'Build wiki'}
      </Button>
    </section>
  );
}

function StateDot({ card }: { card: WikiCard }) {
  return <span role="img" aria-label={`${card.title}: ${STATE_LABEL[card.article]}`} className={cx(styles.dot, styles[card.article])} />;
}

function Outline({ profile, overview, current }: { profile: string; overview: WikiOverview | undefined; current: string }) {
  return (
    <nav aria-label="Wiki pages" className={styles.tree}>
      {!overview && <Skeleton height={160} />}
      {overview && (
        <>
          <PageLink profile={profile} card={overview.home} current={current} />
          {overview.sections.map(section => <SectionNode key={section.title} profile={profile} section={section} current={current} />)}
        </>
      )}
      <div className={styles.legend}>
        <span><span aria-hidden="true" className={cx(styles.dot, styles.current)} />article up to date</span>
        <span><span aria-hidden="true" className={cx(styles.dot, styles.stale)} />newer evidence since it was written</span>
        <span><span aria-hidden="true" className={cx(styles.dot, styles.absent)} />not written yet</span>
      </div>
    </nav>
  );
}

function PageLink({ profile, card, current }: { profile: string; card: WikiCard; current: string }) {
  return (
    <Link to={profileUrl(profile, card.id === HOME ? 'wiki' : `wiki/${encodeURIComponent(card.id)}`)}
      className={cx(styles.pageLink, current === card.id && styles.pageOn)} aria-current={current === card.id ? 'page' : undefined}>
      <span className={styles.grow}>{card.title}</span>
      <StateDot card={card} />
    </Link>
  );
}

function SectionNode({ profile, section, current }: { profile: string; section: WikiSection; current: string }) {
  const [open, setOpen] = useState(true);
  return (
    <div className={styles.group}>
      <button type="button" aria-expanded={open} className={styles.subdir} onClick={() => setOpen(o => !o)}>
        <span aria-hidden="true" className={cx(styles.caret, open && styles.caretOpen)}>›</span>
        <span className={styles.grow}>{section.title}</span>
        <span className="mono">{section.pages.length}</span>
      </button>
      {open && (
        <div className={styles.nested}>
          {section.pages.map(card => <PageLink key={card.id} profile={profile} card={card} current={current} />)}
          {section.sections.map(child => <SectionNode key={child.title} profile={profile} section={child} current={current} />)}
        </div>
      )}
    </div>
  );
}

function Article({ profile, pageId, writingTask, onWrite, onOpen }: {
  profile: string; pageId: string; writingTask: boolean; onWrite: (taskId: string) => void; onOpen: (id: string) => void;
}) {
  const client = useQueryClient();
  const toast = useToast();
  const navigate = useNavigate();
  const location = useLocation();
  const page = useQuery({
    queryKey: qk.wikiPage(profile, pageId),
    queryFn: ({ signal }) => wikiPage(profile, pageId, signal),
    refetchInterval: query => (query.state.data?.card.article === 'writing' && query.state.dataUpdateCount < MAX_WRITING_POLLS ? 4_000 : false)
  });
  const data = page.data;

  const write = useMutation({
    mutationFn: (use?: SlotRole) => writeWikiPage(profile, pageId, use),
    onSuccess: started => {
      onWrite(started.taskId);
      client.invalidateQueries({ queryKey: ['tasks'] });
    },
    onError: e => toast.show('Could not start the article', errorMessage(e), 'error')
  });

  // An unwritten page is written the first time it is opened. Glossary and hidden subjects have no page of their
  // own, and Home has nothing to summarise before the outline places a page.
  const autoWritten = useRef(false);
  useEffect(() => {
    if (!data || autoWritten.current || data.card.article !== 'absent' || !writable(data)) return;
    autoWritten.current = true;
    write.mutate(undefined);
  }, [data]); // eslint-disable-line react-hooks/exhaustive-deps

  // A glossary entry is shown inside the page it belongs to.
  useEffect(() => {
    if (data?.parent) navigate(`${profileUrl(profile, `wiki/${encodeURIComponent(data.parent.id)}`)}#glossary-${encodeURIComponent(pageId)}`, { replace: true });
  }, [data?.parent, navigate, profile, pageId]);

  // Moving off "writing" means the outline's dots and the counts changed too.
  const articleState = data?.card.article;
  const previousState = useRef(articleState);
  useEffect(() => {
    if (previousState.current === 'writing' && articleState !== 'writing') {
      client.invalidateQueries({ queryKey: qk.wikiOverview(profile) });
      client.invalidateQueries({ queryKey: qk.wikiStatus(profile) });
    }
    previousState.current = articleState;
  }, [articleState, client, profile]);

  useEffect(() => {
    if (data && location.hash) document.getElementById(location.hash.slice(1))?.scrollIntoView?.({ block: 'center' });
  }, [data, location.hash]);

  const citations = useMemo(() => (data?.citations ?? []).map(c => c.source ? { ...c, label: originLabel(c.source) } : c), [data]);

  if (page.isPending) return <article className={styles.article}><Skeleton height={28} width="50%" /><Skeleton height={240} /></article>;
  if (page.isError || !data) return <article className={styles.article}><ErrorBanner error={page.error} /></article>;
  if (data.parent) return <article className={styles.article}><Skeleton height={28} width="50%" /></article>;

  const card = data.card;
  const writing = card.article === 'writing' || writingTask || write.isPending;
  const hasArticle = Boolean(data.body);
  const busy = writing || write.isPending;
  return (
    <>
      <article className={styles.article}>
        <div className={styles.prose}>
          <div className={styles.meta}>
            <span>{kindLabel(card.kind)}</span>
            <span className={styles.grow} />
            {hasArticle && card.article === 'stale' && <Pill tone="warn" dot="var(--accent)">out of date</Pill>}
            <span>{plural(card.support, 'memory', 'memories')}</span>
            {hasArticle && (
              <>
                <Button size="sm" disabled={busy} onClick={() => write.mutate(undefined)}>Rewrite</Button>
                <RegenerateWith disabled={busy} onPick={use => write.mutate(use)} />
              </>
            )}
          </div>
          <h2 className={styles.articleTitle}>{card.title}</h2>
          {data.outsideSources.length > 0 && (
            <p className={styles.writtenBy} title={data.outsideSources.map(originLabel).join('\n')}>
              Uses {plural(data.outsideSources.length, 'outside source')}
            </p>
          )}
          {data.aliases.length > 0 && <p className={styles.writtenBy}>Also known as {data.aliases.join(', ')}</p>}
          {hasArticle && <ConflictNoticeLine profile={profile} notices={data.conflicts} />}
          {writing && <p className={styles.writing} role="status">Writing…</p>}
          {data.body && <Markdown source={data.body} variant="article" citations={citations} onWikiLink={onOpen} />}
          {!hasArticle && !writing && data.state === 'hidden' && (
            <div className={styles.noArticle}>
              <p>This subject rests on too few memories for a page of its own, so no article is written for it.</p>
            </div>
          )}
          {!hasArticle && !writing && writable(data) && (
            <div className={styles.noArticle}>
              <p>No article has been written for this page yet.</p>
              <Button variant="primary" onClick={() => write.mutate(undefined)}>Write article</Button>
            </div>
          )}
          {data.glossary.length > 0 && (
            <section aria-label="Glossary" className={styles.listBlock}>
              <SectionLabel as="h3">Glossary</SectionLabel>
              <ul className={styles.glossary}>
                {data.glossary.map(entry => (
                  <li key={entry.id} id={`glossary-${encodeURIComponent(entry.id)}`} tabIndex={-1}>
                    <strong>{entry.title}</strong> <span className={styles.note}>{plural(entry.support, 'memory', 'memories')}</span>
                  </li>
                ))}
              </ul>
            </section>
          )}
          {data.related.length > 0 && (
            <section aria-label="Related" className={styles.listBlock}>
              <SectionLabel as="h3">Related</SectionLabel>
              <div className={styles.chips}>
                {data.related.map(r => <Link key={r.id} to={profileUrl(profile, `wiki/${encodeURIComponent(r.id)}`)} className={styles.chip}>{r.title}</Link>)}
              </div>
            </section>
          )}
        </div>
      </article>
      <Sources profile={profile} page={data} />
    </>
  );
}

/** Whether an article can be written for the page: a page subject, or Home once the outline places a page. */
function writable(page: WikiPageData): boolean {
  return page.state === 'page' && (page.card.kind !== 'home' || page.card.support > 0);
}

function kindLabel(kind: string): string {
  return kind === 'home' ? 'Home' : kind === 'cluster' ? 'Topic' : kind === 'code' ? 'Code' : 'Entity';
}

function Sources({ profile, page }: { profile: string; page: WikiPageData }) {
  return (
    <aside aria-label="Sources" className={styles.sources}>
      <h2>Sources · {page.citations.length}</h2>
      {page.citations.length === 0 && <span className={styles.note}>This page cites no memories.</span>}
      {page.citations.map(c => (
        <Link key={c.ref} id={`source-${c.ref}`} to={profileUrl(profile, `memories/${encodeURIComponent(c.memoryId)}`)} className={styles.source}>
          <span className={styles.ref}>{c.ref.slice(1)}</span>
          <span className={styles.sourceBody}>
            <span className={styles.sourceText}>{c.excerpt}</span>
            <span className={styles.sourceMeta}><TypeChip type={c.type} /> {c.origin}
              {c.source && <span className={styles.outsideBadge} title={originLabel(c.source)}>{c.source.harvester ?? c.source.sourceId}</span>}
            </span>
          </span>
        </Link>
      ))}
    </aside>
  );
}

function WikiSearch({ profile, onOpen }: { profile: string; onOpen: (id: string) => void }) {
  const [text, setText] = useState('');
  const [q, setQ] = useState('');
  useEffect(() => { const t = setTimeout(() => setQ(text.trim()), 250); return () => clearTimeout(t); }, [text]);
  const results = useQuery({ queryKey: qk.wikiSearch(profile, q), queryFn: ({ signal }) => searchWiki(profile, q, 12, signal), enabled: q.length > 1 });
  return (
    <div className={styles.search}>
      <SearchField label="Search the wiki" value={text} onChange={setText} placeholder="Find a page or entity…" onSurface />
      {q.length > 1 && results.data && (
        <div className={styles.searchResults}>
          {results.data.map(card => (
            <button key={card.id} type="button" className={styles.searchResult} onClick={() => { setText(''); onOpen(card.id); }}>
              <StateDot card={card} />
              <span className={styles.grow}>{card.title}</span>
              <span className="mono">{card.kind}</span>
            </button>
          ))}
          {results.data.length === 0 && <span className={styles.note}>Nothing matches “{q}”.</span>}
        </div>
      )}
    </div>
  );
}
