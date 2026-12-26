import React, { createContext, useContext, useEffect, useState } from 'react';
import { ArrowUpRight, ChevronDown, ChevronRight } from 'lucide-react';
import { EngineAPI, type EntityVersionDTO } from '@/api/engine';
import { EntityValue } from './EntityValue';
import type { EntityLinkValue } from './entityFormat';

interface LinkContext {
  projectId?: string;
  /** Shows a linked entity as the main one, when the screen can. */
  onOpenEntity?: (entityId: string) => void;
}

const Links = createContext<LinkContext>({});

/** Lets the entity links below it open: they need to know which project to read. */
export const EntityLinksProvider: React.FC<LinkContext & { children: React.ReactNode }> = ({ projectId, onOpenEntity, children }) => {
  const outer = useContext(Links);
  const open = onOpenEntity ?? outer.onOpenEntity;
  const value = React.useMemo(() => ({ projectId, onOpenEntity: open }), [projectId, open]);
  return <Links.Provider value={value}>{children}</Links.Provider>;
};

/**
 * A link to another entity: its key, type and the version it was made with.
 * Opened, it shows that version in place, whose own links open the same way.
 */
export const EntityLink: React.FC<{ link: EntityLinkValue }> = ({ link }) => {
  const { projectId, onOpenEntity } = useContext(Links);
  const [open, setOpen] = useState(false);
  const Chevron = open ? ChevronDown : ChevronRight;
  const name = <><span className="font-semibold">{link.key}</span> <span className="font-sans text-[11px] text-sand">{link.type} · version {link.version}</span></>;
  if (!projectId) return <span className="font-mono text-linen">{name}</span>;
  return (
    <span className="block font-mono font-normal">
      <button type="button" aria-expanded={open} onClick={() => setOpen(!open)}
        aria-label={`${open ? 'Hide' : 'Show'} ${link.key}, version ${link.version}`}
        className="inline-flex max-w-full items-start gap-1 rounded text-left text-mineral-teal-bright hover:text-linen">
        <Chevron className="mt-0.5 h-3 w-3 shrink-0" aria-hidden="true" /> <span className="min-w-0 break-words">{name}</span>
      </button>
      {open && <LinkedVersion projectId={projectId} link={link} onOpenEntity={onOpenEntity} />}
    </span>
  );
};

/** The fields of the version a link names, and whether the entity has moved on since. */
const LinkedVersion: React.FC<{ projectId: string; link: EntityLinkValue; onOpenEntity?: (entityId: string) => void }> = ({ projectId, link, onOpenEntity }) => {
  const [version, setVersion] = useState<EntityVersionDTO | null>(null);
  const [head, setHead] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let live = true;
    EngineAPI.getEntityVersion(projectId, link.id, link.version)
      .then((found) => { if (live) setVersion(found); })
      .catch((cause) => { if (live) setError(cause instanceof Error ? cause.message : 'The entity could not be loaded'); });
    // The linked version is what matters: without this the notice is left out.
    EngineAPI.getEntity(projectId, link.id).then((found) => { if (live) setHead(found.headVersion); }).catch(() => undefined);
    return () => { live = false; };
  }, [projectId, link.id, link.version]);

  return (
    <span className="mb-1 ml-1.5 mt-1 block border-l border-hairline-strong pl-2.5 text-xs">
      {error && <span className="block font-sans text-desert-rose">{error}</span>}
      {!version && !error && <span className="block font-sans text-sand">Loading…</span>}
      {version && version.chainSha256 !== link.chain_sha256 && (
        <span role="alert" className="mb-1 block font-sans text-[11px] text-desert-rose">
          This version is not the one that was linked: its hash is different.
        </span>
      )}
      {head !== null && head > link.version && (
        <span className="mb-1 block font-sans text-[11px] text-saffron">
          {link.key} is now at version {head}. This link keeps version {link.version}, as signed.
        </span>
      )}
      {version && Object.entries(version.content.data ?? {}).map(([name, value]) => (
        <span key={name} className="grid grid-cols-[minmax(72px,auto)_1fr] gap-x-2 py-0.5">
          <span className="text-sand">{name}</span>
          <span className="min-w-0 break-words"><EntityValue value={value} /></span>
        </span>
      ))}
      {onOpenEntity && (
        <button type="button" onClick={() => onOpenEntity(link.id)}
          className="mt-0.5 inline-flex items-center gap-1 font-sans text-[11px] text-sand underline hover:text-linen">
          Open {link.key} <ArrowUpRight className="h-3 w-3" aria-hidden="true" />
        </button>
      )}
    </span>
  );
};
