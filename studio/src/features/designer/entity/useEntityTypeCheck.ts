import { useEffect, useRef, useState } from 'react';
import { AplAPI, type AplValidationIssue } from '@/api/apl';

const DEBOUNCE_MS = 500;

export type EntityTypeCheck =
  | { state: 'idle' | 'checking' | 'unavailable'; issues: AplValidationIssue[] }
  /** `source` is the text these issues were found in. */
  | { state: 'done'; issues: AplValidationIssue[]; source: string };

/** Engine validation of the YAML being edited, debounced; `null` (text that does not parse) is not sent. */
export function useEntityTypeCheck(source: string | null, projectId: string, resourceId?: string): EntityTypeCheck {
  const [check, setCheck] = useState<EntityTypeCheck>({ state: 'idle', issues: [] });
  const sequence = useRef(0);

  useEffect(() => {
    const current = ++sequence.current;
    if (source === null) {
      setCheck({ state: 'idle', issues: [] });
      return undefined;
    }
    // The last issues stay visible while the next check runs, so the rows do not flicker.
    setCheck((previous) => ({ state: 'checking', issues: previous.issues }));
    const timer = window.setTimeout(() => {
      AplAPI.validate(source, { projectId, resourceId })
        .then((result) => { if (current === sequence.current) setCheck({ state: 'done', issues: result.issues, source }); })
        .catch(() => { if (current === sequence.current) setCheck({ state: 'unavailable', issues: [] }); });
    }, DEBOUNCE_MS);
    return () => window.clearTimeout(timer);
  }, [source, projectId, resourceId]);

  return check;
}
