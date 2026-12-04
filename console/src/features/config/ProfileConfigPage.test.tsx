import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ProfileConfigPage } from './ProfileConfigPage';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

const field = (key: string, kind: string, label: string) => ({ key, scope: 'profile', section: 'importance', tier: 'live', kind, label });

function show(status: object = {}) {
  const calls = mockApi({
    '/v1/config/schema': [
      field('importance.priorities', 'text', 'Priorities note'),
      field('importance.deadline-days', 'int', 'Deadline window (days)'),
      field('importance.scheduled-days', 'int', 'Scheduled window (days)'),
      field('importance.overdue-days', 'int', 'Overdue window (days)'),
      field('importance.zone', 'string', 'Time zone')
    ],
    '/v1/profiles/p/config/detail': {
      global: { importance: { priorities: '', 'deadline-days': 3, 'scheduled-days': 1, 'overdue-days': 7, zone: 'UTC' } },
      overrides: {}, effective: {}
    },
    '/v1/profiles/p/assessment/status': { queued: 5, failed: 2, assessable: 40, lastAssessedAt: '2026-10-01T10:00:00Z', runningTaskId: null, ...status },
    '/v1/profiles/p/assessment/reassess': { taskId: 't1', alreadyRunning: false, requeued: 40 }
  });
  renderAt('/p/:profile', '/p/p', <ProfileConfigPage />);
  return calls;
}

describe('ProfileConfigPage importance section', () => {
  it('rendersATextAreaForThePrioritiesNote', async () => {
    show();
    const note = await screen.findByRole('textbox', { name: 'Priorities note' });
    expect(note.tagName).toBe('TEXTAREA');
    expect(screen.getByRole('heading', { name: 'Now & importance' })).toBeInTheDocument();
  });

  it('warnsThatSavingPrioritiesReassessesTheSpace', async () => {
    show();
    expect(await screen.findByText('5 queued')).toBeInTheDocument();
    await userEvent.type(await screen.findByRole('textbox', { name: 'Priorities note' }), 'Family first');

    expect(await screen.findByText('Saving re-assesses 40 memories in this space and its sub-spaces.')).toBeInTheDocument();
  });

  it('showsNoReassessNoteForOtherChanges', async () => {
    show();
    const days = await screen.findByRole('textbox', { name: 'Deadline window (days)' });
    await userEvent.clear(days);
    await userEvent.type(days, '5');
    expect(await screen.findByText(/unsaved change/)).toBeInTheDocument();
    expect(screen.queryByText(/re-assesses/)).toBeNull();
  });

  it('reassessStartsATaskFromTheAssessmentPanel', async () => {
    const calls = show();
    await userEvent.click(await screen.findByRole('button', { name: 'Re-assess' }));
    await screen.findByText('Re-assessment started');
    expect(calls.find(c => c.url.pathname.endsWith('/assessment/reassess'))?.init?.method).toBe('POST');
  });

  it('showsARunningAssessmentAndDisablesReassess', async () => {
    show({ runningTaskId: 't9' });
    expect(await screen.findByText('Assessing now')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Re-assess' })).toBeDisabled();
  });
});
