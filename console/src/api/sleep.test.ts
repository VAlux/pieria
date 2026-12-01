import { afterEach, describe, expect, it, vi } from 'vitest';
import { sleepStatus, startSleep } from './sleep';
import { mockApi, reply } from '../test/render';

afterEach(() => vi.restoreAllMocks());

describe('sleep api', () => {
  it('reads the status of the encoded profile', async () => {
    const calls = mockApi({ '/v1/profiles/my%20p/sleep': { neverSlept: 3, lastRun: null } });
    const status = await sleepStatus('my p');
    expect(status.neverSlept).toBe(3);
    expect(calls[0].url.pathname).toBe('/v1/profiles/my%20p/sleep');
  });

  it('starts a sleep, passing the limit only when given', async () => {
    const calls = mockApi({ '/v1/profiles/p/sleep/async': reply(202, { taskId: 't1', alreadyRunning: false }) });
    expect(await startSleep('p')).toEqual({ taskId: 't1', alreadyRunning: false });
    await startSleep('p', 20);
    expect(calls[0].init?.method).toBe('POST');
    expect(calls[0].url.search).toBe('');
    expect(calls[1].url.searchParams.get('limit')).toBe('20');
  });

  it('resolves with the running task on 409 instead of throwing', async () => {
    mockApi({ '/v1/profiles/p/sleep/async': reply(409, { taskId: 't7', alreadyRunning: true }) });
    expect(await startSleep('p')).toEqual({ taskId: 't7', alreadyRunning: true });
  });

  it('rethrows any other failure', async () => {
    mockApi({ '/v1/profiles/p/sleep/async': reply(500, { message: 'boom' }) });
    await expect(startSleep('p')).rejects.toMatchObject({ status: 500 });
  });
});
