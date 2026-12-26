import React from 'react';
import { ArrowRight, Check, Minus, Plus, RefreshCw } from 'lucide-react';
import type { EntityChangeDTO } from '@/api/engine';
import { EntityValue } from './EntityValue';
import { EntityLink } from './EntityLink';
import { formatWhen, type LinkListChange, linkListChange } from './entityFormat';
import { CHANGE_STATES } from './entityStates';

const Side: React.FC<{ value: unknown }> = ({ value }) => (
  value === null || value === undefined ? <span className="font-sans text-sand">No value</span>
    : <EntityValue value={value} hiddenLabel="hidden" />
);

const ListRow: React.FC<{ icon: React.ReactNode; label: string; tone: string; children: React.ReactNode }> = ({ icon, label, tone, children }) => (
  <li className="flex items-start gap-2 py-0.5">
    <span className={`flex w-[76px] shrink-0 items-center gap-1 pt-px font-sans text-[11px] font-semibold ${tone}`}>{icon} {label}</span>
    <span className="min-w-0 flex-1">{children}</span>
  </li>
);

/** What becomes of a list of links: who arrives and who leaves, rather than two lists to compare. */
const LinkListRows: React.FC<{ change: LinkListChange }> = ({ change }) => (
  <ul>
    {change.added.map((link) => (
      <ListRow key={link.id} label="Added" tone="text-mineral-teal-bright" icon={<Plus className="h-3 w-3" aria-hidden="true" />}><EntityLink link={link} /></ListRow>
    ))}
    {change.removed.map((link) => (
      <ListRow key={link.id} label="Removed" tone="text-desert-rose" icon={<Minus className="h-3 w-3" aria-hidden="true" />}><EntityLink link={link} /></ListRow>
    ))}
    {change.moved.map(({ from, to }) => (
      <ListRow key={to.id} label="Updated" tone="text-saffron" icon={<RefreshCw className="h-3 w-3" aria-hidden="true" />}>
        <EntityLink link={to} />
        <span className="block font-sans text-[11px] font-normal text-sand">was version {from.version}</span>
      </ListRow>
    ))}
    {change.kept.map((link) => (
      <ListRow key={link.id} label="Unchanged" tone="text-sand" icon={null}><EntityLink link={link} /></ListRow>
    ))}
  </ul>
);

/** A value before and after, for a reader who has to compare them. */
export const ValueChange: React.FC<{ before: unknown; after: unknown }> = ({ before, after }) => {
  const links = linkListChange(before, after);
  return links ? <LinkListRows change={links} /> : <PlainChange before={before} after={after} />;
};

const PlainChange: React.FC<{ before: unknown; after: unknown }> = ({ before, after }) => (
  <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-0.5">
    <span className="min-w-0 break-words text-sand line-through decoration-sand/50"><Side value={before} /></span>
    <ArrowRight className="h-3 w-3 shrink-0 text-saffron" aria-label="becomes" />
    <span className="min-w-0 break-words font-semibold text-linen"><Side value={after} /></span>
  </span>
);

const names = (people: string[]) => people.join(', ');

/**
 * A change request: which entity, why, what becomes of each field the process
 * may change, and who has approved these exact values. The same card serves the
 * person who decides (inbox), the instance and the entity's history.
 */
export const EntityChangeCard: React.FC<{ change: EntityChangeDTO }> = ({ change }) => {
  const state = CHANGE_STATES[change.status];
  const open = change.status === 'OPEN';
  const changed = change.fields.filter((field) => field.changed);
  const same = change.fields.filter((field) => !field.changed);
  // Before anything is proposed, the list shows what may change; afterwards only the rest needs a line.
  const authors = change.proposedBy.filter((person) => person !== change.requestedBy);
  return (
    <div data-testid="entity-change-card" className="flex flex-col gap-3 text-linen">
      <header>
        <div className="flex flex-wrap items-center gap-2">
          <h3 className="font-mono text-sm font-semibold">{change.businessKey}</h3>
          <span className={`rounded-full border px-2 py-0.5 text-[10px] font-semibold ${state.tone}`}>{state.label}</span>
          <span className="ml-auto text-[11px] text-sand">
            {change.committedVersion ? `version ${change.baseVersion} to ${change.committedVersion}`
              : `from version ${change.baseVersion}`}
          </span>
        </div>
        <p className="mt-1 text-[11px] text-sand">
          {change.typeKey} · asked by {change.requestedBy}
          {authors.length > 0 ? `, values by ${names(authors)}` : ''} · {formatWhen(change.openedAt)}
        </p>
      </header>

      <p className="text-xs">
        <span className="text-sand">Reason: </span>
        {change.reason ?? <span className="text-sand">{open ? 'not given yet' : 'none'}</span>}
      </p>
      {change.detail && <p className="text-xs text-sand">Not applied: {change.detail}.</p>}

      {changed.length === 0 ? (
        <p className="text-xs text-sand">{open ? 'No value is proposed yet.' : 'No value changed.'}</p>
      ) : (
        <table className="w-full table-fixed text-xs">
          <thead>
            <tr className="text-left text-[11px] text-sand">
              <th className="w-1/4 py-1 pr-2 font-medium">Field</th>
              <th className="py-1 pr-2 font-medium">{change.status === 'COMMITTED' ? 'Before' : 'Now'}</th>
              <th className="py-1 font-medium">{change.status === 'COMMITTED' ? 'Became' : 'Proposed'}</th>
            </tr>
          </thead>
          <tbody>
            {changed.map((field) => {
              const links = linkListChange(field.before, field.after);
              const problem = field.problem && (
                <span className="mt-0.5 block font-sans text-[11px] font-normal text-desert-rose">{field.problem}</span>
              );
              return (
              <tr key={field.name} className="border-t border-hairline align-top">
                <td className="break-words py-1.5 pr-2" title={field.name}>
                  {field.label ?? <span className="font-mono">{field.name}</span>}
                  {field.classification === 'sensitive' && (
                    <span className="block text-[10px] text-saffron">sensitive</span>
                  )}
                </td>
                {links ? (
                  <td colSpan={2} className="break-words py-1.5 font-mono"><LinkListRows change={links} />{problem}</td>
                ) : (
                  <>
                    <td className="break-words py-1.5 pr-2 font-mono text-sand"><Side value={field.before} /></td>
                    <td className="break-words py-1.5 font-mono font-semibold"><Side value={field.after} />{problem}</td>
                  </>
                )}
              </tr>
              );
            })}
          </tbody>
        </table>
      )}
      {same.length > 0 && (
        <p className="text-[11px] text-sand">
          {changed.length === 0 ? 'This process may change: ' : 'Unchanged: '}
          {names(same.map((field) => field.label ?? field.name))}
        </p>
      )}
      {same.filter((field) => field.problem).map((field) => (
        <p key={field.name} className="text-[11px] text-desert-rose">{field.label ?? field.name}: {field.problem}</p>
      ))}

      {(open || change.approvals.length > 0) && (
        <div className="text-xs">
          <p className="tabular-nums">
            {change.approvals.length} of {change.approvalsNeeded} approval{change.approvalsNeeded === 1 ? '' : 's'}
            {open && change.fourEyes && <span className="text-sand"> · by people who did not ask for or set the values</span>}
          </p>
          <ul>
            {change.approvals.map((approval) => (
              <li key={approval.user} className="mt-1 flex items-center gap-1.5 text-[11px] text-sand">
                <Check className="h-3 w-3 text-mineral-teal-bright" aria-hidden="true" />
                <span className="text-linen">{approval.user}</span> {formatWhen(approval.at)}
              </li>
            ))}
          </ul>
        </div>
      )}
    </div>
  );
};
