import React, { useState } from 'react';
import { Settings2, X } from 'lucide-react';
import type { AplValidationIssue } from '@/api/apl';
import { type Approvals, type EntityTypeModel, type NodePath, TYPE_KEY } from '@/lib/entity/entityTypeModel';
import { Prop, ToolButton, inputClass, smallInputClass } from '../DesignerControls';
import { BusinessKeyBuilder } from './BusinessKeyBuilder';
import { issueField, issueText } from './fieldTypes';

export interface ProjectProcess { key: string; name: string }

interface TypePropertiesProps {
  model: EntityTypeModel;
  issues: AplValidationIssue[];
  processes: ProjectProcess[];
  onMetadata: (patch: Partial<Record<'key' | 'name' | 'description' | 'owner', string>>, coalesceKey: string) => void;
  onBusinessKey: (value: { template: string } | { from_start_input: string }, coalesceKey?: string) => void;
  onPatch: (path: NodePath, patch: Record<string, unknown>, coalesceKey?: string) => void;
  onAddProcess: (key: string) => void;
  onRemoveProcess: (index: number) => void;
  onToggleProcessField: (index: number, field: string) => void;
}

const Panel: React.FC<{ title: string; children: React.ReactNode }> = ({ title, children }) => (
  <section aria-label={title} className="grid grid-cols-[minmax(0,1fr)] gap-2.5 border-t border-hairline pt-3">
    <h5 className="text-[10.5px] font-semibold uppercase tracking-wider text-moss">{title}</h5>
    {children}
  </section>
);

const whole = (value: string): number | undefined => (value === '' ? undefined : Math.trunc(Number(value)));

const ApprovalInputs: React.FC<{
  id: string; approvals: Approvals; fallback: Required<Approvals>;
  onChange: (patch: Partial<Approvals>, coalesceKey?: string) => void;
}> = ({ id, approvals, fallback, onChange }) => (
  <div className="grid grid-cols-[minmax(0,1fr)] gap-2">
    <label className="flex items-center gap-2 text-[12px] text-linen" htmlFor={`${id}-min`}>
      <input id={`${id}-min`} type="number" min={1} max={10} className={smallInputClass} value={approvals.min ?? ''} placeholder={String(fallback.min)}
        onChange={(event) => onChange({ min: whole(event.target.value) }, `${id}-min`)} />
      approval(s) needed
    </label>
    <label className="flex items-start gap-2 text-[12px] text-linen">
      <input type="checkbox" className="mt-0.5 h-3.5 w-3.5 accent-mineral-teal" checked={approvals.four_eyes ?? fallback.four_eyes}
        onChange={(event) => onChange({ four_eyes: event.target.checked })} />
      The person who asks for a change cannot approve it
    </label>
  </div>
);

/** What is true of the whole type: its names, business key, change processes and retention. */
export const TypeProperties: React.FC<TypePropertiesProps> = ({
  model, issues, processes, onMetadata, onBusinessKey, onPatch, onAddProcess, onRemoveProcess, onToggleProcessField,
}) => {
  const [otherKey, setOtherKey] = useState<string | null>(null);
  const own = issues.filter((issue) => !issueField(issue));
  const defaults = { min: model.approvals.min ?? 1, four_eyes: model.approvals.four_eyes ?? true };
  const listed = model.processes.map((process) => process.key);
  const available = processes.filter((process) => !listed.includes(process.key));
  const addOther = () => {
    if (otherKey === null || !TYPE_KEY.test(otherKey) || listed.includes(otherKey)) return;
    onAddProcess(otherKey);
    setOtherKey(null);
  };

  return (
    <div className="grid grid-cols-[minmax(0,1fr)] gap-3">
      <h4 className="flex items-center gap-2 text-[12.5px] font-semibold text-linen">
        <Settings2 className="h-3.5 w-3.5 text-mineral-teal" /> Entity Type
      </h4>
      {own.length > 0 && (
        <ul className="grid gap-1 rounded-md border border-desert-rose/40 bg-desert-rose/10 px-2 py-1.5 text-[11.5px] text-desert-rose">
          {own.map((issue, at) => <li key={at}>{issueText(issue)}</li>)}
        </ul>
      )}
      <Prop label="Key" htmlFor="entity-type-key" hint="The name processes use (metadata.entity.type). Unique in the project.">
        <input id="entity-type-key" className={`${inputClass} font-mono`} value={model.key}
          onChange={(event) => onMetadata({ key: event.target.value.toLowerCase().replace(/\s+/g, '_').replace(/[^a-z0-9_-]/g, '') }, 'key')} />
      </Prop>
      <Prop label="Owner" htmlFor="entity-type-owner">
        <input id="entity-type-owner" className={inputClass} value={model.owner} placeholder="Team or role"
          onChange={(event) => onMetadata({ owner: event.target.value }, 'owner')} />
      </Prop>
      <Prop label="Description" htmlFor="entity-type-description">
        <textarea id="entity-type-description" rows={2} className={`${inputClass} h-auto resize-y py-1.5`} value={model.description}
          onChange={(event) => onMetadata({ description: event.target.value }, 'description')} />
      </Prop>

      <Panel title="Business key">
        <BusinessKeyBuilder model={model} onChange={onBusinessKey} />
      </Panel>

      <Panel title="Who may change an entity">
        <p className="text-[11px] leading-relaxed text-sand">
          A sealed entity only changes through the processes listed here, each limited to the fields you tick.
        </p>
        <ApprovalInputs id="entity-default" approvals={model.approvals} fallback={{ min: 1, four_eyes: true }}
          onChange={(patch, key) => onPatch(['change', 'defaults', 'approvals'], patch, key)} />
        <label className="flex items-center gap-2 text-[12px] text-linen">
          <input type="number" min={1} max={10} aria-label="Approvals for sensitive fields" className={smallInputClass}
            value={model.sensitiveFieldsNeed ?? ''} placeholder={String(Math.max(2, defaults.min))}
            onChange={(event) => onPatch(['change', 'defaults'], { sensitive_fields_need: whole(event.target.value) }, 'sensitive')} />
          for sensitive or pii fields
        </label>
        {model.processes.map((process, index) => (
          <fieldset key={index} data-change-process={process.key} className="grid grid-cols-[minmax(0,1fr)] gap-2 rounded-md border border-hairline bg-charcoal p-2">
            <legend className="sr-only">{process.key}</legend>
            <div className="flex items-start gap-1">
              <span className="min-w-0 flex-1">
                <span className="block truncate text-[12px] font-semibold text-linen">{processes.find((known) => known.key === process.key)?.name ?? process.key}</span>
                <span className="block truncate font-mono text-[10.5px] text-sand">
                  {process.key}{processes.some((known) => known.key === process.key) ? '' : ' · not in this project yet'}
                </span>
              </span>
              <ToolButton label={`Remove ${process.key}`} onClick={() => onRemoveProcess(index)}><X className="h-3 w-3" /></ToolButton>
            </div>
            <div className="grid grid-cols-[minmax(0,1fr)] gap-1" role="group" aria-label={`Fields ${process.key} may change`}>
              {[...model.fields.map((field) => field.name).filter(Boolean), ...process.fields.filter((name) => !model.fields.some((field) => field.name === name))]
                .map((name) => (
                  <label key={name} className="flex items-center gap-2 font-mono text-[11.5px] text-linen-muted">
                    <input type="checkbox" className="h-3.5 w-3.5 accent-mineral-teal" checked={process.fields.includes(name)}
                      onChange={() => onToggleProcessField(index, name)} />
                    <span className="truncate">{name}</span>
                  </label>
                ))}
            </div>
            {process.fields.length === 0 && <p className="text-[11px] text-desert-rose">Tick at least one field.</p>}
            <label className="flex items-center gap-2 text-[11.5px] text-sand">
              <input type="checkbox" className="h-3.5 w-3.5 accent-mineral-teal" checked={!!process.approvals}
                onChange={(event) => onPatch(['change', 'processes', index], { approvals: event.target.checked ? defaults : undefined })} />
              Its own approval rule
            </label>
            {process.approvals && (
              <ApprovalInputs id={`entity-process-${index}`} approvals={process.approvals} fallback={defaults}
                onChange={(patch, key) => onPatch(['change', 'processes', index, 'approvals'], patch, key)} />
            )}
          </fieldset>
        ))}
        {otherKey === null ? (
          <select aria-label="Add a change process" className={inputClass} value=""
            onChange={(event) => { if (event.target.value === ' ') setOtherKey(''); else if (event.target.value) onAddProcess(event.target.value); }}>
            <option value="">Add a process…</option>
            {available.map((process) => <option key={process.key} value={process.key}>{process.name} ({process.key})</option>)}
            <option value=" ">One that does not exist yet…</option>
          </select>
        ) : (
          <div className="flex items-center gap-1">
            <input autoFocus aria-label="Process key" placeholder="process_key" className={`${inputClass} font-mono`} value={otherKey}
              onChange={(event) => setOtherKey(event.target.value.toLowerCase().replace(/\s+/g, '_').replace(/[^a-z0-9_-]/g, ''))}
              onKeyDown={(event) => { if (event.key === 'Enter') addOther(); }} />
            <button type="button" onClick={addOther} disabled={!TYPE_KEY.test(otherKey) || listed.includes(otherKey)}
              className="h-7 rounded-md border border-hairline bg-mocha px-2.5 text-[12px] text-linen hover:bg-mocha-hover disabled:opacity-40">Add</button>
            <ToolButton label="Cancel" onClick={() => setOtherKey(null)}><X className="h-3 w-3" /></ToolButton>
          </div>
        )}
      </Panel>

      <Panel title="Retention">
        <label className="flex items-center gap-2 text-[12px] text-linen">
          Keep for
          <input type="number" min={1} max={100} aria-label="Retention in years" className={smallInputClass} value={model.retentionYears ?? ''} placeholder="–"
            onChange={(event) => onPatch(['retention'], { years: whole(event.target.value) }, 'years')} />
          years
        </label>
        <label className="flex items-center gap-2 text-[12px] text-linen">
          <input type="checkbox" className="h-3.5 w-3.5 accent-mineral-teal" checked={model.legalHoldAllowed}
            onChange={(event) => onPatch(['retention'], { legal_hold: event.target.checked ? 'allowed' : 'not_allowed' })} />
          A legal hold may extend it
        </label>
        <p className="text-[10.5px] leading-snug text-sand-dim">Recorded with the type; nothing is deleted automatically yet.</p>
      </Panel>
    </div>
  );
};
