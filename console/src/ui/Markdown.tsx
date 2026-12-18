import MarkdownIt from 'markdown-it';
import type { StateInline } from 'markdown-it';
import { useMemo } from 'react';
import type { MouseEvent } from 'react';
import { useNavigate } from 'react-router';
import { cx } from './controls';
import styles from './markdown.module.css';

/** A citation an article's `[^E<n>]` marker points at. */
export interface MarkdownCitation {
  ref: string;
  excerpt: string;
  /** Where an outside memory came from; shown with the excerpt on hover. */
  label?: string;
}

interface RenderEnv {
  citations?: MarkdownCitation[];
}

// Model output and stored memories are untrusted. With html:false markdown-it escapes raw HTML,
// and its default validateLink rejects javascript:/vbscript:/data: links.
function createParser(linkify: boolean): MarkdownIt {
  const md = new MarkdownIt({ html: false, linkify, breaks: true });

  const defaultLinkOpen = md.renderer.rules.link_open
    ?? ((tokens, index, options, _env, self) => self.renderToken(tokens, index, options));
  md.renderer.rules.link_open = (tokens, index, options, env, self) => {
    const href = tokens[index].attrGet('href') ?? '';
    if (/^(?:https?:|mailto:)/i.test(href)) {
      tokens[index].attrSet('target', '_blank');
      tokens[index].attrSet('rel', 'noopener noreferrer');
    }
    return defaultLinkOpen(tokens, index, options, env, self);
  };

  // `[^E3]` becomes a citation token, but only when the caller supplied citations, so no other Markdown changes.
  md.inline.ruler.before('link', 'citation_ref', (state: StateInline, silent: boolean) => {
    if (!(state.env as RenderEnv).citations) return false;
    const match = /^\[\^(E\d{1,4})\]/.exec(state.src.slice(state.pos));
    if (!match) return false;
    if (!silent) state.push('citation_ref', '', 0).meta = { ref: match[1] };
    state.pos += match[0].length;
    return true;
  });
  md.renderer.rules.citation_ref = (tokens, index, _options, env: RenderEnv) => {
    const ref = tokens[index].meta.ref as string;
    const citation = env.citations?.find(c => c.ref === ref);
    if (!citation) return md.utils.escapeHtml(`[^${ref}]`);
    return `<sup class="citation"><a href="#source-${ref}" title="${md.utils.escapeHtml(citation.label ? `${citation.label}: ${citation.excerpt}` : citation.excerpt)}">${ref.slice(1)}</a></sup>`;
  };
  return md;
}

const parser = createParser(true);
// A wiki article keeps only the links its validator checked; a bare URL stays text.
const articleParser = createParser(false);

const CITATION = /\[((?:E|S)?\d{1,3})\]/g;

export interface MarkdownProps {
  source: string | null | undefined;
  inline?: boolean;
  className?: string;
  variant?: 'body' | 'answer' | 'article';
  /** Turns `[1]`/`[E1]` markers into links; return null to leave the text alone. */
  citationHref?: (ref: string) => string | null;
  /** Renders `[^E1]` markers as superscript links whose title is the excerpt; they point at `#source-E1`. */
  citations?: MarkdownCitation[];
  /** Called with the subject id when a `wiki:<id>` link is clicked; such links never navigate the browser. */
  onWikiLink?: (id: string) => void;
}

function escapeAttr(value: string): string {
  return value.replace(/&/g, '&amp;').replace(/"/g, '&quot;').replace(/</g, '&lt;');
}

export function renderMarkdown(source: string, inline = false, citationHref?: (ref: string) => string | null, citations?: MarkdownCitation[], linkify = true): string {
  const env: RenderEnv = { citations };
  const md = linkify ? parser : articleParser;
  const html = inline ? md.renderInline(source, env) : md.render(source, env);
  if (!citationHref) return html;
  // Only rewrite text outside tags and code spans; citations never appear inside attributes.
  return html.replace(/(<code[\s\S]*?<\/code>)|(<[^>]+>)|([^<]+)/g, (match, code, tag, text) => {
    if (code || tag || !text) return match;
    return text.replace(CITATION, (whole: string, ref: string) => {
      const href = citationHref(ref);
      return href ? `<a class="citation" href="${escapeAttr(href)}">[${ref}]</a>` : whole;
    });
  });
}

function safeDecode(value: string): string {
  try { return decodeURIComponent(value); } catch { return value; }
}

export function Markdown({ source, inline, className, variant = 'body', citationHref, citations, onWikiLink }: MarkdownProps) {
  const navigate = useNavigate();
  const linkify = variant !== 'article';
  const html = useMemo(() => renderMarkdown(String(source ?? ''), inline, citationHref, citations, linkify), [source, inline, citationHref, citations, linkify]);
  const onClick = (event: MouseEvent<HTMLElement>) => {
    const anchor = (event.target as HTMLElement).closest('a');
    const href = anchor?.getAttribute('href');
    if (!href || event.metaKey || event.ctrlKey || event.shiftKey) return;
    if (/^wiki:/i.test(href)) {
      event.preventDefault();
      onWikiLink?.(safeDecode(href.slice('wiki:'.length)));
      return;
    }
    if (href.startsWith('#')) {
      event.preventDefault();
      const target = document.getElementById(href.slice(1));
      target?.scrollIntoView?.({ behavior: 'smooth', block: 'center' });
      target?.focus?.({ preventScroll: true });
      return;
    }
    if (href.startsWith('/console/')) {
      event.preventDefault();
      navigate(href.slice('/console'.length));
    }
  };
  const Tag = inline ? 'span' : 'div';
  return <Tag className={cx(styles.markdown, styles[variant], className)} onClick={onClick} dangerouslySetInnerHTML={{ __html: html }} />;
}
