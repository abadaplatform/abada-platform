import React, { useEffect, useMemo, useRef } from 'react';
import { tokenizeYaml } from '@/lib/apl/yamlTokens';
import { YAML_TONE } from '@/components/yamlTone';
import { undoShortcut } from '@/lib/history/shortcuts';

const LINE_HEIGHT = 19;
const LAYER = 'col-start-2 row-start-1 m-0 whitespace-pre px-3 py-2.5 font-mono text-[12px]';

export interface LineProblem { line: number; message: string }

/**
 * Editable YAML with line numbers, highlighting and each problem written at the
 * end of its line. A transparent textarea lies over the highlighted text; the
 * designer owns undo, because the graphical view edits the same text.
 */
export const YamlCodeEditor: React.FC<{
  value: string;
  onChange: (value: string) => void;
  onUndo: () => void;
  onRedo: () => void;
  label: string;
  problems: LineProblem[];
  /** Moves the cursor to a line; a new object moves it again. */
  reveal?: { line: number } | null;
  /** Text that is not YAML or JSON: no highlighting. */
  plain?: boolean;
}> = ({ value, onChange, onUndo, onRedo, label, problems, reveal, plain }) => {
  const lines = useMemo(() => {
    if (plain) return value.split('\n').map((text) => [{ kind: 'text' as const, text }]);
    const tokens = tokenizeYaml(value);
    return value.endsWith('\n') ? [...tokens, []] : tokens;
  }, [value, plain]);
  const byLine = useMemo(() => {
    const map = new Map<number, string[]>();
    problems.forEach((problem) => map.set(problem.line, [...(map.get(problem.line) ?? []), problem.message]));
    return map;
  }, [problems]);
  const area = useRef<HTMLTextAreaElement>(null);
  const frame = useRef<HTMLDivElement>(null);
  const latest = useRef(value);
  useEffect(() => { latest.current = value; }, [value]);

  useEffect(() => {
    if (!reveal || !area.current || !frame.current) return;
    const rows = latest.current.split('\n');
    const start = rows.slice(0, reveal.line).reduce((offset, row) => offset + row.length + 1, 0);
    area.current.focus({ preventScroll: true });
    area.current.setSelectionRange(start, start + (rows[reveal.line]?.length ?? 0));
    frame.current.scrollTop = Math.max(0, reveal.line * LINE_HEIGHT - frame.current.clientHeight / 3);
    frame.current.scrollLeft = 0;
  }, [reveal]);

  return (
    <div ref={frame} className="h-full min-h-[12rem] overflow-auto bg-charcoal-ink">
      <div className="grid min-h-full min-w-max grid-cols-[44px_minmax(0,1fr)]" style={{ lineHeight: `${LINE_HEIGHT}px` }}>
        <div aria-hidden="true" className="sticky left-0 z-10 col-start-1 row-start-1 select-none border-r border-hairline bg-charcoal-ink py-2.5 pr-2.5 text-right font-mono text-[10.5px] text-sand-dim/70">
          {lines.map((_, index) => (
            <div key={index} className={byLine.has(index) ? 'font-semibold text-desert-rose' : undefined}>{index + 1}</div>
          ))}
        </div>
        <div aria-hidden="true" className={`${LAYER} pointer-events-none text-linen-muted`}>
          {lines.map((tokens, index) => (
            <div key={index} style={{ height: LINE_HEIGHT }} className={byLine.has(index) ? '-mx-3 bg-desert-rose/10 px-3' : undefined}>
              {tokens.map((token, i) => <span key={i} className={YAML_TONE[token.kind]}>{token.text}</span>)}
              {byLine.has(index) && (
                <span data-line-problem={index + 1} className="ml-6 font-sans text-[11px] text-desert-rose">{byLine.get(index)!.join(' · ')}</span>
              )}
            </div>
          ))}
        </div>
        <textarea ref={area} aria-label={label} value={value} spellCheck={false} wrap="off"
          onChange={(event) => onChange(event.target.value)}
          onKeyDown={(event) => {
            const shortcut = undoShortcut(event.nativeEvent);
            if (shortcut) {
              event.preventDefault();
              event.stopPropagation();
              if (shortcut === 'undo') onUndo(); else onRedo();
              return;
            }
            if (event.key !== 'Tab' || event.shiftKey) return;
            event.preventDefault();
            const target = event.currentTarget;
            const start = target.selectionStart;
            onChange(`${value.slice(0, start)}  ${value.slice(target.selectionEnd)}`);
            requestAnimationFrame(() => { target.selectionStart = target.selectionEnd = start + 2; });
          }}
          className={`${LAYER} h-full w-full resize-none overflow-hidden bg-transparent text-transparent caret-saffron outline-none selection:bg-amethyst/40`}
          style={{ WebkitTextFillColor: 'transparent', lineHeight: `${LINE_HEIGHT}px` }} />
      </div>
    </div>
  );
};
