import { Switch } from './controls';
import styles from './synthesisSwitch.module.css';

export const SYNTHESIS_LABEL = 'Use in clusters and wiki';
export const SYNTHESIS_HELP = 'Its content joins topics and wiki articles, always labelled with this source. Clustering it uses model calls during sleep.';

/** The per-source switch that lets outside content feed clusters and the wiki; the owner reflects the server's answer. */
export function SynthesisSwitch({ checked, disabled, onChange }: { checked: boolean; disabled?: boolean; onChange: (checked: boolean) => void }) {
  return (
    <div className={styles.row}>
      <Switch checked={checked} label={SYNTHESIS_LABEL} disabled={disabled} onChange={onChange} />
      <div className={styles.text}>
        <span className={styles.label}>{SYNTHESIS_LABEL}</span>
        <span className={styles.help}>{SYNTHESIS_HELP}</span>
      </div>
    </div>
  );
}
