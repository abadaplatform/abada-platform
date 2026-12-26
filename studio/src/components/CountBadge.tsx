import React from 'react';

const TONES = {
  /** Something waits for the user. */
  attention: 'bg-saffron text-charcoal',
  /** Something is in progress; nothing is asked. */
  running: 'bg-sage-green/15 text-sage-green border border-sage-green/40',
} as const;

/** The count beside a tab's label. Nothing at zero; `label` reads the count out in words. */
export const CountBadge: React.FC<{ count: number; label: string; tone: keyof typeof TONES }> = ({ count, label, tone }) => (
  count > 0 ? (
    <span title={label}
      className={`inline-flex h-4 min-w-4 shrink-0 items-center justify-center rounded-full px-1 text-[10px] font-bold leading-none tabular-nums ${TONES[tone]}`}>
      <span aria-hidden="true">{count > 99 ? '99+' : count}</span>
      <span className="sr-only">{label}</span>
    </span>
  ) : null
);
