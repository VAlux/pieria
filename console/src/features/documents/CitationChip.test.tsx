import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import { CitationChip } from './CitationChip';
import type { Citation, DocumentFormat } from '../../api/documents';
import { mockApi, renderAt, reply } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const formats: DocumentFormat[] = [
  { id: 'pdf', displayName: 'PDF', extensions: ['pdf'], inlineViewable: true },
  { id: 'docx', displayName: 'Word', extensions: ['docx'], inlineViewable: false }
];
const present = { '/v1/profiles/p/documents/d1': { document: { id: 'd1' }, parts: [] } };

function chip(citation: Citation) {
  renderAt('/p/:profile', '/p/p', <CitationChip citation={citation} profile="p" formats={formats} />);
}

describe('CitationChip', () => {
  it('chipShowsTitleAndLabelAndLinksToThePart', async () => {
    mockApi(present);
    chip({ documentId: 'd1', format: 'docx', title: 'Report.docx', part: 2, label: 'Budget', locator: { heading: 'Budget' } });
    const link = await screen.findByRole('link', { name: /Report\.docx · Budget/ });
    expect(link).toHaveAttribute('href', '/p/p/documents/d1?part=2');
    expect(screen.queryByRole('link', { name: /open original/ })).toBeNull();
  });

  it('chipOpensPdfAtPage', async () => {
    mockApi(present);
    chip({ documentId: 'd1', format: 'pdf', title: 'Paper.pdf', part: 2, label: 'page 3', locator: { page: 3 } });
    const original = await screen.findByRole('link', { name: 'open original' });
    expect(original).toHaveAttribute('href', '/v1/profiles/p/documents/d1/original#page=3');
    expect(original).toHaveAttribute('target', '_blank');
  });

  it('chipOpensLinkedDocumentAtItsUrl', async () => {
    mockApi(present);
    chip({ documentId: 'd1', format: 'html', title: 'Article', url: 'https://example.com/a' });
    const original = await screen.findByRole('link', { name: 'open original' });
    expect(original).toHaveAttribute('href', 'https://example.com/a');
    expect(original).toHaveAttribute('rel', 'noopener noreferrer');
    expect(screen.getByRole('link', { name: /Article/ })).toHaveAttribute('href', '/p/p/documents/d1');
  });

  it('chipChecksTheDocumentWithoutItsParts', async () => {
    const calls = mockApi(present);
    chip({ documentId: 'd1', format: 'pdf', title: 'Paper.pdf' });
    await screen.findByRole('link', { name: /Paper\.pdf/ });
    expect(calls.map(c => c.url.search)).toEqual(['?parts=false']);
  });

  it('chipShowsDocumentRemovedOn404', async () => {
    mockApi({ '/v1/profiles/p/documents/d1': reply(404, { error: 'not_found', message: 'gone' }) });
    chip({ documentId: 'd1', format: 'pdf', title: 'Paper.pdf', part: 0, label: 'page 1', locator: { page: 1 } });
    expect(await screen.findByText(/Paper\.pdf · document removed/)).toBeInTheDocument();
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('keepsTheLinkWhenTheCheckFailsForAnotherReason', async () => {
    const calls = mockApi({ '/v1/profiles/p/documents/d1': reply(500, { error: 'boom' }) });
    chip({ documentId: 'd1', format: 'pdf', title: 'Paper.pdf' });
    await vi.waitFor(() => expect(calls.length).toBe(1));
    expect(await screen.findByRole('link', { name: /Paper\.pdf/ })).toBeInTheDocument();
    expect(screen.queryByText(/document removed/)).toBeNull();
  });
});
