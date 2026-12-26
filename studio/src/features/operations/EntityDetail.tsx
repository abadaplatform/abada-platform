import React, { useCallback, useEffect, useState } from 'react';
import { ExternalLink, ShieldAlert, ShieldCheck } from 'lucide-react';
import { EngineAPI, EntityDiffDTO, EntitySummaryDTO, EntityVerificationDTO, EntityVersionDTO } from '@/api/engine';
import { JsonViewer } from '@/components/json/JsonViewer';
import { EntityLinksProvider } from './EntityLink';
import { EntityStateBadge } from './EntityStateBadge';
import { EntityValue } from './EntityValue';
import { formatWhen } from './entityFormat';
import { ValueChange } from './EntityChangeCard';

const SYSTEM_LABELS: [string, string][] = [
  ['process_key', 'Process'], ['process_version', 'Process version'], ['instance_id', 'Instance'], ['activity_id', 'Created by step'],
  ['started_by', 'Started by'], ['started_at', 'Started'], ['ended_at', 'Ended'], ['sealed_at', 'Sealed'],
];

/**
 * One sealed Business Entity: its data, where every field came from, the
 * instance that produced it and an integrity check the engine recomputes.
 * Mount it with the entity id as `key`. `version` pins it to one version, such as
 * the one an instance read; otherwise the reader picks among all of them.
 */
export const EntityDetail: React.FC<{
  projectId: string;
  entity: Pick<EntitySummaryDTO, 'id' | 'typeKey' | 'businessKey' | 'headVersion'>
    & Partial<Pick<EntitySummaryDTO, 'createdByInstanceId'>>;
  version?: number;
  /** Opens the instance that sealed the entity; leave out when already there. */
  onOpenInstance?: (instanceId: string) => void;
  /** Shown after the data and before the technical part, such as the changes of the entity. */
  children?: React.ReactNode;
}> = ({ projectId, entity, version: pinnedVersion, onOpenInstance, children }) => {
  const [picked, setPicked] = useState<number | null>(null);
  const shownVersion = pinnedVersion ?? picked ?? entity.headVersion;
  const [diff, setDiff] = useState<EntityDiffDTO | null>(null);
  const [version, setVersion] = useState<EntityVersionDTO | null>(null);
  const [versionError, setVersionError] = useState<string | null>(null);
  const [verification, setVerification] = useState<EntityVerificationDTO | null>(null);
  const [verifying, setVerifying] = useState(false);

  useEffect(() => {
    let live = true;
    EngineAPI.getEntityVersion(projectId, entity.id, shownVersion)
      .then((found) => { if (live) { setVersion(found); setVersionError(null); } })
      .catch((cause) => { if (live) setVersionError(cause instanceof Error ? cause.message : 'The entity could not be loaded'); });
    setDiff(null);
    if (shownVersion > 1) {
      // The version itself is what matters: without the comparison the screen still shows it.
      EngineAPI.getEntityDiff(projectId, entity.id, shownVersion - 1, shownVersion)
        .then((found) => { if (live) setDiff(found); }).catch(() => undefined);
    }
    return () => { live = false; };
  }, [projectId, entity.id, shownVersion]);

  const change = version?.content.change;

  const verify = useCallback(async () => {
    setVerifying(true);
    try {
      setVerification(await EngineAPI.verifyEntity(projectId, entity.id));
    } catch (cause) {
      setVerification({ entityId: entity.id, valid: false, headVersion: entity.headVersion, versions: [],
        problems: [cause instanceof Error ? cause.message : 'Verification failed'] });
    } finally {
      setVerifying(false);
    }
  }, [projectId, entity.id, entity.headVersion]);

  return (
    <EntityLinksProvider projectId={projectId}>
    <div className="flex flex-col gap-3">
      <header className="flex flex-wrap items-start gap-2">
        <div className="min-w-0">
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="font-mono text-sm font-semibold text-linen">{entity.businessKey}</h3>
            <EntityStateBadge state="SEALED" />
          </div>
          <p className="text-[11px] text-sand">
            {entity.typeKey}{version ? ` (type v${version.typeVersion})` : ''} · version {shownVersion}
            {shownVersion < entity.headVersion ? ` of ${entity.headVersion}` : ''}
            {version ? ` · ${change ? 'change asked' : 'sealed'} by ${version.committedBy}` : ''}
          </p>
        </div>
        <div className="ml-auto flex items-center gap-2">
          {pinnedVersion === undefined && entity.headVersion > 1 && (
            <label className="flex items-center gap-1 text-[11px] text-sand">
              Version
              <select aria-label="Entity version" value={shownVersion} onChange={(event) => setPicked(Number(event.target.value))}
                className="rounded-control border border-hairline bg-charcoal px-1.5 py-1 text-[11px] text-linen">
                {Array.from({ length: entity.headVersion }, (_, index) => entity.headVersion - index).map((number) => (
                  <option key={number} value={number}>{number}{number === entity.headVersion ? ' (current)' : ''}</option>
                ))}
              </select>
            </label>
          )}
          {entity.createdByInstanceId && onOpenInstance && (
            <button type="button" onClick={() => onOpenInstance(entity.createdByInstanceId as string)}
              className="flex items-center gap-1 rounded-control border border-hairline px-2 py-1 text-[11px] text-sand hover:border-hairline-strong hover:text-linen">
              <ExternalLink className="h-3 w-3" aria-hidden="true" /> Open instance
            </button>
          )}
          <button type="button" onClick={() => void verify()} disabled={verifying}
            className="flex items-center gap-1 rounded-control border border-hairline px-2 py-1 text-[11px] text-sand hover:border-hairline-strong hover:text-linen disabled:opacity-50">
            <ShieldCheck className="h-3 w-3" aria-hidden="true" /> {verifying ? 'Verifying…' : 'Verify'}
          </button>
        </div>
      </header>

      {verification && (
        <div role="status" className={`rounded-control border px-3 py-2 text-xs ${verification.valid
          ? 'border-mineral-teal/40 text-mineral-teal-bright' : 'border-desert-rose/50 text-desert-rose'}`}>
          {verification.valid ? (
            <span className="flex items-center gap-1.5"><ShieldCheck className="h-3.5 w-3.5" aria-hidden="true" />
              Intact: every version matches its hash, its chain link and its signature.</span>
          ) : (
            <>
              <span className="flex items-center gap-1.5 font-semibold"><ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                Integrity check failed</span>
              <ul className="mt-1 list-disc pl-5">
                {verification.problems.map((problem) => <li key={problem}>{problem}</li>)}
              </ul>
            </>
          )}
        </div>
      )}

      {versionError && <p className="text-xs text-desert-rose">{versionError}</p>}
      {!version && !versionError && <p className="text-xs text-sand">Loading…</p>}
      {version && (
        <>
          {change && (
            <section aria-label="What changed" className="rounded-control border border-hairline px-3 py-2 text-xs">
              <h4 className="text-[11px] font-semibold uppercase tracking-wider text-sand">What changed since version {shownVersion - 1}</h4>
              <p className="mt-1 text-linen">{change.reason}</p>
              {diff && diff.changes.map((field) => (
                <div key={field.name} className="mt-1.5 grid grid-cols-[minmax(80px,1fr)_3fr] gap-2 font-mono">
                  <span className="text-sand" title={field.label ?? undefined}>{field.name}</span>
                  <ValueChange before={field.before} after={field.after} />
                </div>
              ))}
              <p className="mt-2 text-[11px] text-sand">
                Approved by {change.approved_by.map((approval) => approval.user).join(', ')} · process{' '}
                <span className="font-mono">{change.process}</span>
                {version.sourceInstanceId && onOpenInstance && (
                  <> · <button type="button" className="underline hover:text-linen"
                    onClick={() => onOpenInstance(version.sourceInstanceId as string)}>open its instance</button></>
                )}
              </p>
            </section>
          )}
          <table className="w-full text-xs">
            <caption className="mb-1 text-left text-[11px] font-semibold uppercase tracking-wider text-sand">Data</caption>
            <thead>
              <tr className="text-left text-[11px] text-sand">
                <th className="py-1 pr-2 font-medium">Field</th>
                <th className="py-1 pr-2 font-medium">Value</th>
                <th className="py-1 font-medium">Came from</th>
              </tr>
            </thead>
            <tbody>
              {Object.entries(version.content.data ?? {}).map(([field, value]) => (
                <tr key={field} className="border-t border-hairline align-top">
                  <td className="py-1.5 pr-2 font-mono text-linen">{field}</td>
                  <td className="max-w-[320px] break-words py-1.5 pr-2 font-mono">
                    <EntityValue value={value} />
                  </td>
                  <td className="py-1.5 font-mono text-[11px] text-sand">
                    {version.content.provenance?.[field]?.expression ?? '—'}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}

      {children}

      {version && (
        <>
          <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-xs">
            {SYSTEM_LABELS.map(([key, label]) => {
              const value = version.content.system?.[key];
              if (value === undefined || value === null) return null;
              return (
                <React.Fragment key={key}>
                  <dt className="text-sand">{label}</dt>
                  <dd className="font-mono text-linen">{key.endsWith('_at') ? formatWhen(value) : String(value)}</dd>
                </React.Fragment>
              );
            })}
            <dt className="text-sand">Chain hash</dt>
            <dd className="break-all font-mono text-[11px] text-linen">{version.chainSha256}</dd>
            <dt className="text-sand">Signed with</dt>
            <dd className="font-mono text-[11px] text-linen">{version.keyId}</dd>
          </dl>

          <div>
            <p className="mb-1 text-[11px] font-semibold uppercase tracking-wider text-sand">Sealed content</p>
            <JsonViewer data={version.content} label="fields" compact height={260} />
          </div>
        </>
      )}
    </div>
    </EntityLinksProvider>
  );
};
