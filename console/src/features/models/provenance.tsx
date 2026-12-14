import { useEffect, useId, useState } from 'react';
import type { SlotRole } from '../../api/models';
import { useModelSlots } from '../../api/queries';
import { Button, TextInput } from '../../ui/controls';
import { MenuItem, Popover, usePopover } from '../../ui/overlay';

/** Rewrites an asset with a chosen member of the big slot, even when its evidence has not changed. */
export function RegenerateWith({ disabled, onPick }: { disabled?: boolean; onPick: (use: SlotRole) => void }) {
  const popover = usePopover();
  const slots = useModelSlots();
  const big = slots.data?.find(s => s.slot === 'big');
  const noFallback = Boolean(big) && !big?.fallback;
  const pick = (use: SlotRole) => { popover.close(); onPick(use); };
  return (
    <>
      <Button ref={popover.anchor} size="sm" aria-haspopup="menu" aria-expanded={popover.open} disabled={disabled} onClick={popover.toggle}>
        Regenerate with…
      </Button>
      <Popover anchor={popover.anchor} open={popover.open} onClose={popover.close} label="Regenerate with" align="end">
        <MenuItem onSelect={() => pick('primary')} detail={big ? `${big.primary.providerName} · ${big.primary.model}` : undefined}>Primary</MenuItem>
        <MenuItem onSelect={() => pick('fallback')} disabled={noFallback} title={noFallback ? 'The big slot has no fallback model.' : undefined}
          detail={big ? (big.fallback ? `${big.fallback.providerName} · ${big.fallback.model}` : 'none set') : undefined}>Fallback</MenuItem>
      </Popover>
    </>
  );
}

/**
 * A "Written by" model filter: suggests the chat models the slots run now and accepts any other
 * name, since older assets may have been written by a model no slot uses any more.
 */
export function WrittenByInput({ value, onChange, className }: { value: string; onChange: (value: string) => void; className?: string }) {
  const id = useId();
  const slots = useModelSlots();
  const known = [...new Set((slots.data ?? []).filter(s => s.slot !== 'embedding')
    .flatMap(s => [s.primary, s.fallback, s.pendingPrimary, s.pendingFallback]).flatMap(a => (a ? [a.model] : [])))];
  return (
    <label className={className}>
      <span>Written by</span>
      <TextInput mono list={`${id}-models`} value={value} placeholder="any model" aria-label="Written by"
        onChange={e => onChange(e.target.value)} />
      <datalist id={`${id}-models`}>{known.map(m => <option key={m} value={m} />)}</datalist>
    </label>
  );
}

/** The trimmed text once typing pauses, or null when empty: the value a list query filters on. */
export function useSettledFilter(text: string, delayMs = 250): string | null {
  const [settled, setSettled] = useState<string | null>(null);
  useEffect(() => {
    const t = setTimeout(() => setSettled(text.trim() || null), delayMs);
    return () => clearTimeout(t);
  }, [text, delayMs]);
  return settled;
}
