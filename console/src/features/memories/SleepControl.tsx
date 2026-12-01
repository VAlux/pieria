import { useEffect, useRef } from 'react';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router';
import { qk } from '../../api/queries';
import { sleepStatus, startSleep } from '../../api/sleep';
import { listTasks } from '../../api/tasks';
import { errorMessage } from '../../api/client';
import { integer } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button } from '../../ui/controls';
import { DisabledHint, useToast } from '../../ui/overlay';
import styles from './memories.module.css';

/** How many memories still wait for a sleep, and a button to start one. Hidden when there is nothing to do. */
export function SleepControl({ profile }: { profile: string }) {
  const toast = useToast();
  const navigate = useNavigate();
  const client = useQueryClient();
  const status = useQuery({ queryKey: qk.sleep(profile), queryFn: ({ signal }) => sleepStatus(profile, signal), enabled: Boolean(profile) });
  const tasks = useQuery({
    queryKey: qk.tasks(profile),
    queryFn: ({ signal }) => listTasks(profile, signal),
    enabled: Boolean(profile),
    refetchInterval: query => (query.state.data?.some(isRunningSleep) ? 5_000 : false)
  });
  const running = tasks.data?.some(isRunningSleep) ?? false;
  // A finished sleep stamped memories: refresh the count, the moons and any open memory.
  const wasRunning = useRef(running);
  useEffect(() => {
    if (wasRunning.current && !running) {
      client.invalidateQueries({ queryKey: qk.sleep(profile) });
      client.invalidateQueries({ queryKey: ['profile', profile, 'memories'] });
      client.invalidateQueries({ queryKey: ['profile', profile, 'memory'] });
    }
    wasRunning.current = running;
  }, [running, profile, client]);
  const start = useMutation({
    mutationFn: () => startSleep(profile),
    onSuccess: result => {
      toast.show(result.alreadyRunning ? 'A sleep is already running' : 'Sleep started', undefined, 'info',
        { label: 'View tasks', onSelect: () => navigate(profileUrl(profile, 'tasks')) });
      client.invalidateQueries({ queryKey: qk.sleep(profile) });
      client.invalidateQueries({ queryKey: ['tasks'] });
    },
    onError: error => toast.show('Could not start sleep', errorMessage(error), 'error')
  });

  const neverSlept = status.data?.neverSlept ?? 0;
  if (neverSlept === 0 && !running) return null;

  const button = (
    <Button variant="primary" size="lg" disabled={running || start.isPending} onClick={() => start.mutate()}>Sleep now</Button>
  );
  return (
    <div className={styles.sleepBlock}>
      <span className={styles.sleepCount}>{integer(neverSlept)} not slept yet</span>
      {running ? <DisabledHint reason="A sleep is already running.">{button}</DisabledHint> : button}
    </div>
  );
}

function isRunningSleep(task: { kind: string; status: string }): boolean {
  return task.kind === 'sleep' && task.status === 'RUNNING';
}
