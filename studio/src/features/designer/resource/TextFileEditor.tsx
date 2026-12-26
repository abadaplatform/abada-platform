import React, { useMemo, useState } from 'react';
import { FileText } from 'lucide-react';
import { useSnapshotHistory } from '@/lib/history/useSnapshotHistory';
import { textProblem, textTypeOf } from '@/lib/resources/textFile';
import { YamlCodeEditor } from '../entity/YamlCodeEditor';
import { ResourceEditorFrame } from './ResourceEditorFrame';

interface TextFileEditorProps {
  /** The file being edited; absent for a new file, which is named here. */
  file?: { name: string; contentType: string; source: string };
  location: string;
  onSave: (file: { name: string; contentType: string; source: string }) => Promise<void>;
  onClose: () => void;
}

/** Writes a text file (JSON, YAML, Markdown, CSV…) in Studio. The name gives the format. */
export const TextFileEditor: React.FC<TextFileEditorProps> = ({ file, location, onSave, onClose }) => {
  const [name, setName] = useState(file?.name ?? '');
  const history = useSnapshotHistory(file?.source ?? '');
  const { present: source, set } = history;
  const contentType = file?.contentType || textTypeOf(name) || 'text/plain';
  const problem = useMemo(() => textProblem(contentType, source), [contentType, source]);
  const highlighted = /json|yaml/.test(contentType);

  return (
    <ResourceEditorFrame
      label="Text file editor"
      icon={<FileText className="h-4 w-4 shrink-0 text-amethyst" />}
      title={file ? <span className="truncate text-[14px] font-semibold text-linen">{file.name}</span> : (
        <input autoFocus aria-label="File name" value={name} placeholder="e.g. claim.schema.json" onChange={(event) => setName(event.target.value)}
          className="w-64 max-w-[50vw] rounded border border-hairline bg-charcoal px-2 py-0.5 text-[13px] font-semibold text-linen placeholder:font-normal placeholder:text-sand-dim focus:border-mineral-teal focus:outline-none" />
      )}
      location={location}
      dirty={source !== (file?.source ?? '') || name !== (file?.name ?? '')}
      history={history}
      saveLabel="Save file"
      blocked={name.trim() ? null : 'give the file a name first.'}
      onSave={() => onSave({ name: name.trim(), contentType, source })}
      onClose={onClose}
      status={<>
        <span className="font-mono">{contentType}</span>
        {problem && <span className="ml-3 text-saffron">This {contentType.includes('json') ? 'JSON' : 'YAML'} does not read yet{problem.line === undefined ? '' : `, line ${problem.line + 1}`}: {problem.message}</span>}
      </>}
    >
      <YamlCodeEditor value={source} label="File content" plain={!highlighted} problems={problem?.line === undefined ? [] : [{ line: problem.line, message: problem.message }]}
        onChange={(text) => set(text, 'text')} onUndo={history.undo} onRedo={history.redo} />
    </ResourceEditorFrame>
  );
};
