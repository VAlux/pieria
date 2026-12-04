import { afterEach, describe, expect, it, vi } from 'vitest';
import { correctAttention, getNow } from './now';
import { mockApi } from '../test/render';

afterEach(() => vi.restoreAllMocks());

describe('now api', () => {
  it('sendsAsOfGroupAndCursorAsQueryParameters', async () => {
    const calls = mockApi({ '/v1/profiles/my%20p/now': { asOf: 'x', multiSpace: false, waiting: 0, failed: 0, groups: [] } });
    await getNow('my p', { asOf: '2026-10-01T23:59:59+02:00', group: 3, limit: 5, cursor: 'c1', includeDismissed: true });
    const params = calls[0].url.searchParams;
    expect(params.get('asOf')).toBe('2026-10-01T23:59:59+02:00');
    expect(params.get('group')).toBe('3');
    expect(params.get('limit')).toBe('5');
    expect(params.get('cursor')).toBe('c1');
    expect(params.get('includeDismissed')).toBe('true');
  });

  it('sendsNothingForOmittedParameters', async () => {
    const calls = mockApi({ '/v1/profiles/p/now': { groups: [] } });
    await getNow('p', {});
    expect(calls[0].url.search).toBe('');
  });

  it('sendsNullToClearAnOverride', async () => {
    const calls = mockApi({ '/v1/profiles/p/memories/m1/attention': { memoryId: 'm1' } });
    await correctAttention('p', 'm1', { importance: null });
    expect(calls[0].init?.method).toBe('PUT');
    expect(calls[0].init?.body).toBe('{"importance":null}');
  });

  it('leavesAbsentFieldsOutOfThePatch', async () => {
    const calls = mockApi({ '/v1/profiles/p/memories/m1/attention': { memoryId: 'm1' } });
    await correctAttention('p', 'm1', { anchor: { kind: 'deadline', value: '2026-12-10' }, pinned: true });
    expect(calls[0].init?.body).toBe('{"anchor":{"kind":"deadline","value":"2026-12-10"},"pinned":true}');
  });
});
