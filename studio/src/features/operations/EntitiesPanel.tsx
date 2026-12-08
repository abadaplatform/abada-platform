import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { ExternalLink, Lock, Search, ShieldAlert, ShieldCheck } from 'lucide-react';
import { EngineAPI, EntitySummaryDTO, EntityVerificationDTO, EntityVersionDTO } from '@/api/engine';
import { JsonValueInline } from '@/components/json/JsonInline';
import { JsonViewer } from '@/components/json/JsonViewer';

/** Key of the object that replaces a pii value the caller may not read (engine: EntityReader.PII_MARKER). */
const PII_MARKER = '$pii';

interface EntitiesPanelProps {
  projectId?: string;
  /** Opens the instance that sealed the entity. */
  onOpenInstance?: (instanceId: string) => void;
}

const isEncrypted = (value: unknown) =>
  typeof value === 'object' && value !== null && !Array.isArray(value)
  && Object.keys(value).length === 1 && PII_MARKER in value;

const SYSTEM_LABELS: [string, string][] = [
  ['process_key', 'Process'], ['process_version', 'Process version'], ['instance_id', 'Instance'],
  ['started_by', 'Started by'], ['started_at', 'Started'], ['ended_at', 'Ended'], ['sealed_at', 'Sealed'],
];

const when = (iso: unknown) => (typeof iso === 'string' && iso ? new Date(iso).toLocaleString() : '—');

/**
 * The Business Entities of a project (ADR-004, B2): the entities its processes
 * sealed, each with its data, where every field came from, the instance that
 * produced it and an integrity check the engine recomputes. Read-only: an
 * entity changes only through a change request (B4).
 */
export const EntitiesPanel: React.FC<EntitiesPanelProps> = ({ projectId, onOpenInstance }) => {
  const [entities, setEntities] = useState<EntitySummaryDTO[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [type, setType] = useState('ALL');
  const [search, setSearch] = useState('');
  const [selected, setSelected] = useState<EntitySummaryDTO | null>(null);
  const [version, setVersion] = useState<EntityVersionDTO | null>(null);
  const [versionError, setVersionError] = useState<string | null>(null);
  const [verification, setVerification] = useState<EntityVerificationDTO | null>(null);
  const [verifying, setVerifying] = useState(false);

  useEffect(() => {
    if (!projectId) return;
    let live = true;
    setLoading(true);
    EngineAPI.getEntities(projectId)
      .then((found) => { if (live) { setEntities(found); setError(null); } })
      .catch((cause) => { if (live) setError(cause instanceof Error ? cause.message : 'Entities could not be loaded'); })
      .finally(() => { if (live) setLoading(false); });
    return () => { live = false; };
  }, [projectId]);

  const types = useMemo(() => [...new Set(entities.map((entity) => entity.typeKey))].sort(), [entities]);
  const shown = useMemo(() => {
    const needle = search.trim().toLowerCase();
    return entities.filter((entity) => (type === 'ALL' || entity.typeKey === type)
      && (!needle || entity.businessKey.toLowerCase().includes(needle)));
  }, [entities, type, search]);

  const open = useCallback((entity: EntitySummaryDTO) => {
    if (!projectId) return;
    setSelected(entity);
    setVersion(null);
    setVersionError(null);
    setVerification(null);
    EngineAPI.getEntityVersion(projectId, entity.id, entity.headVersion).then(setVersion)
      .catch((cause) => setVersionError(cause instanceof Error ? cause.message : 'The entity could not be loaded'));
  }, [projectId]);

  const verify = useCallback(async () => {
    if (!projectId || !selected) return;
    setVerifying(true);
    try {
      setVerification(await EngineAPI.verifyEntity(projectId, selected.id));
    } catch (cause) {
      setVerification({ entityId: selected.id, valid: false, headVersion: selected.headVersion, versions: [],
        problems: [cause instanceof Error ? cause.message : 'Verification failed'] });
    } finally {
      setVerifying(false);
    }
  }, [projectId, selected]);

  if (!projectId) return <p className="p-4 text-xs text-sand">Open a project to see its entities.</p>;

  return (
    <div className="flex h-full min-h-0 flex-col gap-3 p-4 text-linen">
      <div className="flex flex-wrap items-center gap-2">
        <label className="flex items-center gap-1.5 text-[11px] text-sand">
          Type
          <select aria-label="Entity type" value={type} onChange={(event) => setType(event.target.value)}
            className="rounded-control border border-hairline bg-charcoal px-2 py-1 text-xs text-linen">
            <option value="ALL">All types</option>
            {types.map((key) => <option key={key} value={key}>{key}</option>)}
          </select>
        </label>
        <label className="flex flex-1 items-center gap-1.5 rounded-control border border-hairline bg-charcoal px-2 py-1">
          <Search className="h-3.5 w-3.5 text-sand" aria-hidden="true" />
          <input aria-label="Search business keys" value={search} onChange={(event) => setSearch(event.target.value)}
            placeholder="Business key" className="w-full bg-transparent text-xs text-linen outline-none placeholder:text-sand" />
        </label>
      </div>
      {error && <p className="text-xs text-desert-rose">{error}</p>}

      <div className="grid min-h-0 flex-1 grid-cols-[minmax(200px,2fr)_3fr] gap-3">
        <ul aria-label="Entities" className="min-h-0 overflow-y-auto rounded-panel border border-hairline">
          {loading && <li className="p-3 text-xs text-sand">Loading…</li>}
          {!loading && shown.length === 0 && (
            <li className="p-3 text-xs text-sand">
              {entities.length === 0
                ? 'No entity yet. A process with metadata.entity seals one when an instance completes.'
                : 'No entity matches.'}
            </li>
          )}
          {shown.map((entity) => (
            <li key={entity.id}>
              <button type="button" onClick={() => open(entity)} aria-current={selected?.id === entity.id ? 'true' : undefined}
                className={`flex w-full flex-col items-start gap-0.5 border-b border-hairline px-3 py-2 text-left transition-colors hover:bg-mocha ${
                  selected?.id === entity.id ? 'bg-mocha' : ''}`}>
                <span className="font-mono text-xs text-linen">{entity.businessKey}</span>
                <span className="text-[11px] text-sand">
                  {entity.typeKey} · v{entity.headVersion} · {entity.status.toLowerCase()} · {when(entity.createdAt)}
                </span>
              </button>
            </li>
          ))}
        </ul>

        <section aria-label="Entity" className="min-h-0 overflow-y-auto rounded-panel border border-hairline p-3">
          {!selected && <p className="text-xs text-sand">Select an entity to see its data and where it came from.</p>}
          {selected && (
            <div className="flex flex-col gap-3">
              <header className="flex flex-wrap items-start gap-2">
                <div className="min-w-0">
                  <h3 className="font-mono text-sm font-semibold text-linen">{selected.businessKey}</h3>
                  <p className="text-[11px] text-sand">
                    {selected.typeKey}{version ? ` (type v${version.typeVersion})` : ''} · version {selected.headVersion}
                    {version ? ` · sealed by ${version.committedBy}` : ''}
                  </p>
                </div>
                <div className="ml-auto flex items-center gap-2">
                  {selected.createdByInstanceId && onOpenInstance && (
                    <button type="button" onClick={() => onOpenInstance(selected.createdByInstanceId as string)}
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
                          <td className="max-w-[260px] break-words py-1.5 pr-2 font-mono">
                            {isEncrypted(value) ? (
                              <span title="Personal data, encrypted. Operators, maintainers and owners of the project can read it."
                                className="inline-flex items-center gap-1 rounded-full border border-dashed border-hairline-strong px-1.5 font-sans text-[10px] font-semibold uppercase tracking-wider text-sand">
                                <Lock className="h-2.5 w-2.5" aria-hidden="true" /> encrypted
                              </span>
                            ) : <JsonValueInline value={value} />}
                          </td>
                          <td className="py-1.5 font-mono text-[11px] text-sand">
                            {version.content.provenance?.[field]?.expression ?? '—'}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>

                  <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-xs">
                    {SYSTEM_LABELS.map(([key, label]) => {
                      const value = version.content.system?.[key];
                      if (value === undefined || value === null) return null;
                      return (
                        <React.Fragment key={key}>
                          <dt className="text-sand">{label}</dt>
                          <dd className="font-mono text-linen">{key.endsWith('_at') ? when(value) : String(value)}</dd>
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
          )}
        </section>
      </div>
    </div>
  );
};
