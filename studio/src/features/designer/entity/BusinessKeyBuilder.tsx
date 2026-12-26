import React, { useEffect, useState } from 'react';
import { ArrowLeft, ArrowRight, X } from 'lucide-react';
import { type EntityTypeModel, type KeyPart, keyFieldProblem, keyParts, keyTemplate } from '@/lib/entity/entityTypeModel';
import { sampleKey } from '@/lib/entity/entityTypeSample';
import { Segmented, ToolButton, inputClass, smallInputClass } from '../DesignerControls';

/**
 * How an entity gets its business key: a template made of fields, text and a
 * running number, or a start input that carries it.
 */
export const BusinessKeyBuilder: React.FC<{
  model: EntityTypeModel;
  onChange: (value: { template: string } | { from_start_input: string }, coalesceKey?: string) => void;
}> = ({ model, onChange }) => {
  const template = model.template ?? '';
  // Kept here so that a text part being retyped does not vanish while it is empty.
  const [parts, setParts] = useState<KeyPart[]>(() => keyParts(template));
  useEffect(() => setParts((current) => (keyTemplate(current) === template ? current : keyParts(template))), [template]);

  const update = (next: KeyPart[], coalesceKey?: string) => {
    setParts(next);
    onChange({ template: keyTemplate(next) }, coalesceKey);
  };
  const replace = (index: number, part: KeyPart, coalesceKey?: string) =>
    update(parts.map((old, at) => (at === index ? part : old)), coalesceKey);
  const swap = (index: number, other: number) => {
    const next = [...parts];
    [next[index], next[other]] = [next[other], next[index]];
    update(next);
  };

  const fromInput = model.fromStartInput !== undefined;
  const usable = model.fields.find((field) => field.name && !keyFieldProblem(field) && !parts.some((part) => part.kind === 'field' && part.field === field.name));
  const add = 'h-6 rounded border border-hairline bg-charcoal px-2 text-[11px] text-sand hover:text-linen disabled:opacity-40';

  return (
    <div className="grid grid-cols-[minmax(0,1fr)] gap-2">
      <Segmented value={fromInput ? 'input' : 'template'}
        onChange={(mode) => onChange(mode === 'input' ? { from_start_input: 'business_key' } : { template: 'ENT-${seq:6}' })}
        options={[{ value: 'template', label: 'Built by Abada' }, { value: 'input', label: 'Given at start' }]} />
      {fromInput ? (
        <label className="grid gap-1 text-[11.5px] text-sand">
          Start input that carries the key
          <input className={`${inputClass} font-mono`} value={model.fromStartInput}
            onChange={(event) => onChange({ from_start_input: event.target.value.replace(/[^A-Za-z0-9_]/g, '') }, 'from_start_input')} />
        </label>
      ) : (
        <>
          <ol aria-label="Business key parts" className="grid grid-cols-[minmax(0,1fr)] gap-1">
            {parts.map((part, index) => {
              const missing = part.kind === 'field' && !model.fields.some((field) => field.name === part.field);
              return (
                <li key={index} className="flex items-center gap-1">
                  {part.kind === 'text' && (
                    <input aria-label={`Text, part ${index + 1}`} className={`${inputClass} font-mono`} value={part.text}
                      onChange={(event) => replace(index, { kind: 'text', text: event.target.value.replace(/[^A-Za-z0-9._/-]/g, '') }, `key-part-${index}`)} />
                  )}
                  {part.kind === 'field' && (
                    <select aria-label={`Field, part ${index + 1}`} className={`${inputClass} font-mono ${missing ? 'border-desert-rose' : ''}`} value={part.field}
                      onChange={(event) => replace(index, { kind: 'field', field: event.target.value })}>
                      {missing && <option value={part.field}>{part.field} (no such field)</option>}
                      {model.fields.filter((field) => field.name).map((field) => {
                        const problem = keyFieldProblem(field);
                        return <option key={field.name} value={field.name} disabled={!!problem}>{field.name}{problem ? ` (${problem})` : ''}</option>;
                      })}
                    </select>
                  )}
                  {part.kind === 'seq' && (
                    <span className="flex w-full min-w-0 items-center gap-1.5 text-[11.5px] text-sand">
                      Number,
                      <input aria-label="Digits of the running number" type="number" min={1} max={12} className={smallInputClass} value={part.digits}
                        onChange={(event) => replace(index, { kind: 'seq', digits: Math.min(12, Math.max(1, Math.trunc(Number(event.target.value)) || 1)) }, 'key-digits')} />
                      digits
                    </span>
                  )}
                  <ToolButton label={`Move part ${index + 1} earlier`} disabled={index === 0} onClick={() => swap(index, index - 1)}><ArrowLeft className="h-3 w-3" /></ToolButton>
                  <ToolButton label={`Move part ${index + 1} later`} disabled={index === parts.length - 1} onClick={() => swap(index, index + 1)}><ArrowRight className="h-3 w-3" /></ToolButton>
                  <ToolButton label={`Remove part ${index + 1}`} onClick={() => update(parts.filter((_, at) => at !== index))}><X className="h-3 w-3" /></ToolButton>
                </li>
              );
            })}
          </ol>
          <div className="flex flex-wrap gap-1">
            <button type="button" className={add} onClick={() => update([...parts, { kind: 'text', text: '-' }])}>+ Text</button>
            <button type="button" className={add} disabled={!usable}
              title={usable ? undefined : 'Needs another required field that is not personal data'}
              onClick={() => usable && update([...parts, { kind: 'field', field: usable.name }])}>+ Field</button>
            <button type="button" className={add} disabled={parts.some((part) => part.kind === 'seq')}
              onClick={() => update([...parts, { kind: 'seq', digits: 6 }])}>+ Number</button>
          </div>
        </>
      )}
      <p className="text-[11px] text-sand">Example: <output className="font-mono text-[12px] text-mineral-teal-bright" data-key-example>{sampleKey(model)}</output></p>
      <p className="text-[10.5px] leading-snug text-sand-dim">The key never changes. Its fields must be required and hold no personal data.</p>
    </div>
  );
};
