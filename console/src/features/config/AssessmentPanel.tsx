import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from 'react-router';
import { assessmentStatus, reassess } from '../../api/now';
import { errorMessage } from '../../api/client';
import { qk } from '../../api/queries';
import { dateTime, integer } from '../../lib/format';
import { profileUrl } from '../../lib/routes';
import { Button } from '../../ui/controls';
import { Badge } from '../../ui/display';
import { DisabledHint, useToast } from '../../ui/overlay';
import styles from './config.module.css';

/** How far the importance assessment has got for a space, and a way to run it again. */
export function AssessmentPanel({ profile }: { profile: string }) {
  const toast = useToast();
  const navigate = useNavigate();
  const client = useQueryClient();
  const status = useQuery({
    queryKey: qk.assessment(profile),
    queryFn: ({ signal }) => assessmentStatus(profile, signal),
    refetchInterval: query => (query.state.data?.runningTaskId ? 5_000 : false)
  });
  const start = useMutation({
    mutationFn: () => reassess(profile),
    onSuccess: result => {
      toast.show(result.alreadyRunning ? 'A re-assessment is already running' : 'Re-assessment started', undefined, 'info',
        { label: 'View tasks', onSelect: () => navigate(profileUrl(profile, 'tasks')) });
      client.invalidateQueries({ queryKey: qk.assessment(profile) });
      client.invalidateQueries({ queryKey: ['tasks'] });
    },
    onError: error => toast.show('Could not start the re-assessment', errorMessage(error), 'error')
  });

  const data = status.data;
  if (!data) return null;
  const running = Boolean(data.runningTaskId);
  const button = <Button disabled={running || start.isPending} onClick={() => start.mutate()}>Re-assess</Button>;
  return (
    <div className={styles.assessment}>
      <span className={styles.assessmentFigures}>
        <span>{integer(data.queued)} queued</span>
        <span>{integer(data.failed)} failed</span>
        <span>Last assessed {data.lastAssessedAt ? dateTime(data.lastAssessedAt) : 'never'}</span>
      </span>
      {running && (
        <>
          <Badge tone="info" sans>Assessing now</Badge>
          <Link to={profileUrl(profile, 'tasks')}>View task</Link>
        </>
      )}
      <span className={styles.grow} />
      {running ? <DisabledHint reason="An assessment is already running.">{button}</DisabledHint> : button}
    </div>
  );
}
