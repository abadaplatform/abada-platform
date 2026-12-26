import type { FormSchema } from '@/features/inbox/formSchema';
import { useSnapshotHistory } from '@/lib/history/useSnapshotHistory';

/** Undo/redo for the form designer. */
export function useFormHistory(initial: FormSchema) {
  const { present: schema, ...history } = useSnapshotHistory(initial);
  return { schema, ...history };
}
