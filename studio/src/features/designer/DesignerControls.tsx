import React from 'react';

/** Controls shared by the full-screen designers (forms, entity types). */

const inputBase = 'h-7 rounded-md border border-hairline bg-charcoal px-2 text-[12px] text-linen ' +
  'focus:outline-none focus:border-mineral-teal';
export const inputClass = `w-full ${inputBase}`;
/** A short number written inside a sentence. */
export const smallInputClass = `w-14 shrink-0 ${inputBase}`;

export const Prop: React.FC<{ label: string; htmlFor?: string; hint?: React.ReactNode; children: React.ReactNode }> = ({
  label, htmlFor, hint, children,
}) => (
  <div className="grid gap-1">
    <label htmlFor={htmlFor} className="text-[11.5px] font-medium text-sand">{label}</label>
    {children}
    {hint && <div className="text-[10.5px] leading-snug text-sand-dim">{hint}</div>}
  </div>
);

export const ToolButton: React.FC<{ label: string; onClick: () => void; disabled?: boolean; large?: boolean; children: React.ReactNode }> = ({
  label, onClick, disabled, large, children,
}) => (
  <button type="button" title={label} aria-label={label} disabled={disabled}
    onClick={(event) => { event.stopPropagation(); onClick(); }}
    className={`flex items-center justify-center rounded text-sand hover:bg-mocha hover:text-linen disabled:opacity-35 ${large ? 'h-7 w-7' : 'h-5 w-5'}`}>
    {children}
  </button>
);

export function Segmented<T extends string>({ value, onChange, options }: {
  value: T; onChange: (value: T) => void; options: { value: T; label: string; icon?: React.ReactNode }[];
}) {
  return (
    <div className="inline-flex gap-0.5 rounded-md border border-hairline bg-mocha-deep p-0.5" role="group">
      {options.map((option) => (
        <button key={option.value} type="button" aria-pressed={value === option.value} onClick={() => onChange(option.value)}
          className={`flex h-6 items-center gap-1 rounded px-2 text-[11.5px] font-medium ${value === option.value
            ? 'bg-mocha-hover text-linen' : 'text-sand hover:text-linen'}`}>
          {option.icon}{option.label}
        </button>
      ))}
    </div>
  );
}
