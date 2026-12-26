import React from 'react';
import type { CallProcessConfig, EntityAttachConfig, EntityCreateConfig, ForEachConfig } from '@/types';
import { useProjectEntityTypes } from '@/features/designer/form/projectEntityTypes';
import type { EntityTypeModel } from '@/lib/entity/entityTypeModel';
import { forEachProblem } from '@/lib/apl/agentFields';
import { issuesAt } from '@/lib/apl/issues';
import { CallProcessEditor } from './AgentEditors';
import { ErrorRoutesEditor, TimeoutEditor } from './RouteEditors';
import { Field, FieldIssues, Note, NumberInput, Section } from './InspectorKit';
import { INPUT, MONO_INPUT, TEXTAREA } from './fieldStyles';
import type { NodeEditorProps } from './nodeEditor';

/** The `on_error` and `on_timeout` boundaries every kind of work shares. */
export const FailureRoutes: React.FC<NodeEditorProps & {
  onError?: Parameters<typeof ErrorRoutesEditor>[0]['value'];
  onTimeout?: Parameters<typeof TimeoutEditor>[0]['value'];
  summary?: string;
}> = ({ node, nodes, issues, routeTo, onError, onTimeout, summary }) => (
  <Section id="failures" title="Errors and timeouts" summary={summary}
    issues={[...issuesAt(issues, 'on_error'), ...issuesAt(issues, 'on_timeout')]}>
    <ErrorRoutesEditor value={onError} nodes={nodes} excludeId={node.id}
      onSetRule={(code, target) => routeTo({ kind: 'error', ...(code ? { code } : {}) }, target)} />
    <TimeoutEditor value={onTimeout} nodes={nodes} excludeId={node.id}
      onChange={(after, target) => routeTo({ kind: 'timeout', after }, target)} />
  </Section>
);

/** An engine task: the topic an external worker picks up. */
export const EngineTaskEditor: React.FC<NodeEditorProps> = (props) => {
  const { node, issues, update } = props;
  const config = node.engineTaskConfig ?? { service: '' };
  return (
    <>
      <Section id="work" title="Work" issues={issuesAt(issues, 'service')}>
        <Field label="Service topic" apl="service" issues={issuesAt(issues, 'service')}
          help="Workers subscribed to this topic acquire the job with a durable lease and report back.">
          <input aria-label="Service topic" value={config.service} placeholder="crm.sync" className={MONO_INPUT}
            onChange={(e) => update({ ...node, engineTaskConfig: { ...config, service: e.target.value } })} />
        </Field>
      </Section>
      <FailureRoutes {...props} onError={config.onError} onTimeout={config.onTimeout}
        summary="Where the instance goes when the worker reports an error or the job takes too long. Without a route a failure opens an incident." />
    </>
  );
};

/** A script: the in-transaction code and its language. */
export const ScriptEditor: React.FC<NodeEditorProps> = ({ node, issues, update }) => {
  const config = node.scriptConfig ?? { script: '', format: 'javascript' };
  return (
    <Section id="script" title="Script" issues={[...issuesAt(issues, 'script'), ...issuesAt(issues, 'format')]}>
      <Note tone="warning">
        Runs inside the workflow transaction, with no CPU limit. Deployable only when the operator enables
        scripts. Prefer a decision table or an engine task for anything slow or external.
      </Note>
      <Field label="Code" apl="script" issues={issuesAt(issues, 'script')}
        help={<>Instance variables are available by name and in the <span className="font-mono text-mineral-teal">variables</span> map; changed values are written back.</>}>
        <textarea aria-label="Script" rows={9} value={config.script} className={`${TEXTAREA} font-mono`}
          placeholder="variables.total = variables.amount * 1.2;"
          onChange={(e) => update({ ...node, scriptConfig: { ...config, script: e.target.value } })} />
      </Field>
      <Field label="Language" apl="format" issues={issuesAt(issues, 'format')}>
        <select aria-label="Script language" value={config.format || 'javascript'} className={INPUT}
          onChange={(e) => update({ ...node, scriptConfig: { ...config, format: e.target.value } })}>
          <option value="javascript">JavaScript</option>
        </select>
      </Field>
    </Section>
  );
};

/** An Entity Type key, with the types of the project as suggestions. */
const EntityTypeInput: React.FC<{ value: string; types: EntityTypeModel[] | null; onChange: (key: string) => void }> = ({ value, types, onChange }) => {
  const list = React.useId();
  return (
    <>
      <input aria-label="Entity type" value={value} list={list} placeholder="customer_file" className={MONO_INPUT}
        onChange={(e) => onChange(e.target.value.trim())} />
      <datalist id={list}>
        {types?.map((type) => <option key={type.key} value={type.key}>{type.name}</option>)}
      </datalist>
    </>
  );
};

const AppendToField: React.FC<Pick<NodeEditorProps, 'issues'> & { value?: string; onChange: (value: string | undefined) => void }> = ({ issues, value, onChange }) => (
  <Field label="Also add it to a list" apl="append_to" issues={issuesAt(issues, 'append_to')}
    help="Optional. A list variable, created when it does not exist. In a loop it gathers several entities, ready for a field that links a list.">
    <input aria-label="Append to" value={value ?? ''} placeholder="owners" className={MONO_INPUT}
      onChange={(e) => onChange(e.target.value.trim() || undefined)} />
  </Field>
);

/** Reading a sealed Business Entity: its type, the key that finds it and the variable that receives it. */
export const EntityAttachEditor: React.FC<NodeEditorProps> = ({ node, projectId, issues, update }) => {
  const { types } = useProjectEntityTypes(projectId);
  const config: EntityAttachConfig = node.entityAttachConfig ?? { entityType: '', key: '', mode: 'read', resultVariable: '' };
  const set = (patch: Partial<EntityAttachConfig>) => update({ ...node, entityAttachConfig: { ...config, ...patch } });
  return (
    <Section id="entity" title="Entity to read"
      issues={['entity_type', 'key', 'mode', 'result_variable', 'append_to'].flatMap((key) => issuesAt(issues, key))}
      summary="Read only. The instance keeps the version it read, even if the entity changes later.">
      <Field label="Entity type" apl="entity_type" issues={issuesAt(issues, 'entity_type')}>
        <EntityTypeInput value={config.entityType} types={types} onChange={(entityType) => set({ entityType })} />
      </Field>
      <Field label="Business key" apl="key" issues={issuesAt(issues, 'key')}
        help={<>Gives the key of the entity, to read it as it is now. Or give a link another entity holds, such as <span className="font-mono text-mineral-teal">{'${company.data.owner}'}</span>, to read the version it names. If it cannot be read, the step stops with an incident.</>}>
        <input aria-label="Business key" value={config.key} placeholder="${customer_ref}" className={MONO_INPUT}
          onChange={(e) => set({ key: e.target.value })} />
      </Field>
      <Field label="Result variable" apl="result_variable" issues={issuesAt(issues, 'result_variable')}
        help={<>Receives <span className="font-mono text-mineral-teal">id, type, key, version, data</span>. Personal (pii) fields are left out of it.</>}>
        <input aria-label="Result variable" value={config.resultVariable} placeholder="customer" className={MONO_INPUT}
          onChange={(e) => set({ resultVariable: e.target.value.trim() })} />
      </Field>
      <AppendToField issues={issues} value={config.appendTo} onChange={(appendTo) => set({ appendTo })} />
    </Section>
  );
};

/** Creating a Business Entity on the way: its type, what fills each field and the variable that receives it. */
export const EntityCreateEditor: React.FC<NodeEditorProps> = ({ node, projectId, issues, update }) => {
  const { types } = useProjectEntityTypes(projectId);
  const config: EntityCreateConfig = node.entityCreateConfig ?? { entityType: '', resultVariable: '' };
  const set = (patch: Partial<EntityCreateConfig>) => update({ ...node, entityCreateConfig: { ...config, ...patch } });
  const mapping = config.mapping ?? {};
  const type = types?.find((candidate) => candidate.key === config.entityType);
  const fields = type?.fields ?? [];
  // A line for a field the type does not have stays visible, so it can be removed.
  const strays = Object.keys(mapping).filter((name) => !fields.some((field) => field.name === name));
  const map = (name: string, expression: string) => {
    const { [name]: _, ...rest } = mapping;
    // The order of the lines is the order of the type, whatever was typed first.
    const next = expression ? { ...rest, [name]: expression } : rest;
    const order = [...fields.map((field) => field.name), ...strays];
    set({ mapping: Object.fromEntries(Object.entries(next).sort(([a], [b]) => order.indexOf(a) - order.indexOf(b))) });
  };
  return (
    <Section id="entity" title="Entity to create"
      issues={['entity_type', 'mapping', 'result_variable', 'append_to'].flatMap((key) => issuesAt(issues, key))}
      summary="Signed as soon as this step runs. It stays even if the process stops later, or if a change that links it is refused.">
      <Field label="Entity type" apl="entity_type" issues={issuesAt(issues, 'entity_type')}>
        <EntityTypeInput value={config.entityType} types={types} onChange={(entityType) => set({ entityType })} />
      </Field>
      <Field label="What fills each field" apl="mapping" issues={issuesAt(issues, 'mapping')}
        help="An expression per field. Leave a field empty when a task form linked to this type fills it.">
        {fields.length + strays.length === 0 ? (
          <Note>{config.entityType && types ? `No entity type "${config.entityType}" in this project yet.` : 'Choose an entity type to see its fields.'}</Note>
        ) : (
          <div className="divide-y divide-hairline overflow-hidden rounded-lg border border-hairline bg-charcoal">
            {[...fields.map((field) => field.name), ...strays].map((name) => {
              const field = fields.find((candidate) => candidate.name === name);
              return (
                <label key={name} className="flex items-center gap-1.5 px-2 py-1.5">
                  <span className={`w-28 shrink-0 truncate font-mono text-[11px] ${field ? 'text-linen' : 'text-desert-rose'}`}
                    title={field ? field.label || name : `${name} is not a field of this type`}>
                    {name}{field?.required && <span className="text-desert-rose" title="Required">*</span>}
                  </span>
                  <input aria-label={`Field ${name}`} value={mapping[name] ?? ''} className={MONO_INPUT}
                    placeholder={field ? `\${${name}}` : ''} onChange={(e) => map(name, e.target.value)} />
                </label>
              );
            })}
          </div>
        )}
      </Field>
      <Field label="Result variable" apl="result_variable" issues={issuesAt(issues, 'result_variable')}
        help={<>Receives <span className="font-mono text-mineral-teal">id, type, key, version, data</span>. Map a field that links an entity to this variable.</>}>
        <input aria-label="Result variable" value={config.resultVariable} placeholder="owner" className={MONO_INPUT}
          onChange={(e) => set({ resultVariable: e.target.value.trim() })} />
      </Field>
      <AppendToField issues={issues} value={config.appendTo} onChange={(appendTo) => set({ appendTo })} />
    </Section>
  );
};

const DEFAULT_LOOP: ForEachConfig = { items: '', itemInput: 'item', maxItems: 100, results: 'results' };

/** A call process or for each: the child process, its inputs and outputs, and for a for each the list it runs over. */
export const CallProcessNodeEditor: React.FC<NodeEditorProps> = (props) => {
  const { node, issues, update } = props;
  const config: CallProcessConfig = node.callProcessConfig ?? { process: '' };
  const loop = config.forEach;
  const set = (callProcessConfig: CallProcessConfig) => update({ ...node, callProcessConfig });
  const setLoop = (patch: Partial<ForEachConfig>) => set({ ...config, forEach: { ...(loop ?? DEFAULT_LOOP), ...patch } });
  const loopIssues = ['items', 'item_input', 'max_items', 'max_parallel', 'results'].flatMap((key) => issuesAt(issues, key));
  const problem = forEachProblem(config);
  return (
    <>
      {loop && (
        <Section id="for-each" title="For each item" issues={loopIssues}
          summary="One child instance per item, a bounded number at a time. Item values never enter the audit history, only counts.">
          <Field label="Items" apl="items" issues={issuesAt(issues, 'items')} help="An expression that evaluates to a list.">
            <input aria-label="Items" value={loop.items} placeholder="${documents}" className={MONO_INPUT}
              onChange={(e) => setLoop({ items: e.target.value })} />
          </Field>
          <Field label="Each item goes to child variable" apl="item_input" issues={issuesAt(issues, 'item_input')}>
            <input aria-label="Item variable" value={loop.itemInput} placeholder="document" className={MONO_INPUT}
              onChange={(e) => setLoop({ itemInput: e.target.value.trim() })} />
          </Field>
          <div className="grid grid-cols-2 gap-3">
            <Field label="Max items" apl="max_items" issues={issuesAt(issues, 'max_items')} help="A longer list fails before any child starts.">
              <NumberInput label="Max items" value={loop.maxItems} min={1} max={1000} placeholder="100"
                onChange={(value) => setLoop({ maxItems: value ?? 0 })} />
            </Field>
            <Field label="At a time" apl="max_parallel" issues={issuesAt(issues, 'max_parallel')} help="Default 1.">
              <NumberInput label="Max parallel" value={loop.maxParallel} min={1} max={50} placeholder="1"
                onChange={(maxParallel) => setLoop({ maxParallel })} />
            </Field>
          </div>
          <Field label="Results variable" apl="results" issues={issuesAt(issues, 'results')}
            help="Receives one entry per item, in order: { index, ok, outputs } or { index, ok: false, error }.">
            <input aria-label="Results variable" value={loop.results} placeholder="check_results" className={MONO_INPUT}
              onChange={(e) => setLoop({ results: e.target.value.trim() })} />
          </Field>
          {problem && <p className="text-[10px] text-desert-rose">{problem}</p>}
        </Section>
      )}
      <Section id="child" title={loop ? 'Child process per item' : 'Child process'}
        issues={['process', 'inputs', 'outputs', 'max_depth'].flatMap((key) => issuesAt(issues, key))}
        summary={loop
          ? 'Outputs name the fields of each result entry and the child variable each is copied from.'
          : 'The child runs as its own governed instance; only the declared outputs come back.'}>
        <CallProcessEditor config={config} onChange={set} />
        <FieldIssues issues={['process', 'inputs', 'outputs', 'max_depth'].flatMap((key) => issuesAt(issues, key))} />
      </Section>
      <FailureRoutes {...props} onError={config.onError} onTimeout={config.onTimeout}
        summary={loop
          ? 'A failed item is recorded and the others run to the end; then the error route is taken once. Without one an incident opens.'
          : 'Where the instance goes when the child fails or takes too long. Without a route an incident opens.'} />
    </>
  );
};
