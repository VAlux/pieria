import { describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { MemoryRouter } from 'react-router';
import { Markdown } from './Markdown';

const citations = [{ ref: 'E1', memoryId: 'm1', excerpt: 'The daemon owns the store', type: 'fact', origin: 'direct', validity: [] }];

const renderMd = (source: string, onWikiLink?: (id: string) => void) =>
  render(<MemoryRouter><Markdown source={source} variant="article" citations={citations} onWikiLink={onWikiLink} /></MemoryRouter>);

describe('Markdown', () => {
  it('renders [^E1] as a <sup> link with the citation excerpt and leaves raw HTML escaped', () => {
    const { container } = renderMd('Claim.[^E1] <script>alert(1)</script>');
    const sup = container.querySelector('sup');
    expect(sup).not.toBeNull();
    const link = sup!.querySelector('a')!;
    expect(link).toHaveAttribute('href', '#source-E1');
    expect(link).toHaveAttribute('title', 'The daemon owns the store');
    expect(link.textContent).toBe('1');
    expect(container.querySelector('script')).toBeNull();
    expect(container.textContent).toContain('<script>');
  });

  it('calls onWikiLink for wiki: links instead of navigating', async () => {
    const onWikiLink = vi.fn();
    renderMd('See [Storage](wiki:topic-9) and [out](https://example.com).', onWikiLink);
    await userEvent.click(screen.getByRole('link', { name: 'Storage' }));
    expect(onWikiLink).toHaveBeenCalledWith('topic-9');
    expect(screen.getByRole('link', { name: 'out' })).toHaveAttribute('target', '_blank');
  });
});
