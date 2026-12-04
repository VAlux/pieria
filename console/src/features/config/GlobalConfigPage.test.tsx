import { afterEach, describe, expect, it, vi } from 'vitest';
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { GlobalConfigPage } from './GlobalConfigPage';
import { mockApi, renderAt } from '../../test/render';

afterEach(() => vi.restoreAllMocks());

describe('GlobalConfigPage', () => {
  it('letsTheGlobalPrioritiesNoteBeEditedInATextArea', async () => {
    mockApi({
      '/v1/config': {
        configFile: '/tmp/pieria.properties', restartCommand: 'pieria daemon restart',
        entries: [{
          key: 'pieria.importance.priorities', section: 'importance', tier: 'live', kind: 'text', options: [],
          label: 'Priorities note', value: '', provenance: 'default', 'restart-pending': false, 'default-value': ''
        }]
      }
    });
    renderAt('/p/:profile', '/p/p', <GlobalConfigPage />);

    await userEvent.click(await screen.findByRole('button', { name: /Now & importance/ }));

    const note = screen.getByRole('textbox', { name: 'Priorities note' });
    expect(note.tagName).toBe('TEXTAREA');
  });
});
