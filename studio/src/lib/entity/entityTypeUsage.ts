import { parse } from 'yaml';
import type { ProcessDefinitionDTO } from '@/api/engine';
import type { EntityTypeModel } from './entityTypeModel';

/** A deployed process that creates or changes entities of a type, and the fields it fills. */
export interface EntityTypeUse {
  processKey: string;
  name: string;
  version: number;
  fields: string[];
  /** It changes existing entities instead of creating new ones, so it need not fill the required fields. */
  changes?: boolean;
}

/** The current version of every deployed process that creates or changes entities of the type. */
export function usesOfType(definitions: ProcessDefinitionDTO[], typeKey: string): EntityTypeUse[] {
  const current = new Map<string, ProcessDefinitionDTO>();
  for (const definition of definitions) {
    if ((current.get(definition.id)?.version ?? 0) < definition.version) current.set(definition.id, definition);
  }
  return [...current.values()].flatMap((definition) => {
    if (definition.schemaType !== 'APL_NATIVE' || !definition.bpmnXml) return [];
    try {
      const source = parse(definition.bpmnXml);
      const entity = source?.metadata?.entity;
      const use = { processKey: definition.id, name: definition.name || definition.id, version: definition.version };
      const nodes: { type?: string; entity_type?: string; mapping?: object }[] = source?.flow?.nodes ?? [];
      const steps = nodes.filter((node) => node.type === 'entity-create' && node.entity_type === typeKey);
      return [
        // A process in read mode starts on an entity: it maps no field and pins no type version.
        ...(entity?.type === typeKey && entity.mode !== 'read' ? [{ ...use,
          ...(entity.mode === 'change' ? { changes: true } : {}),
          // Linked task forms fill fields the source does not map; only the engine knows them all.
          fields: definition.entityFields ?? Object.keys(entity.mapping ?? {}) }] : []),
        // Steps that create an entity on the way fill it too.
        ...(steps.length > 0 ? [{ ...use, fields: definition.createdEntityFields?.[typeKey]
          ?? [...new Set(steps.flatMap((step) => Object.keys(step.mapping ?? {})))] }] : []),
      ];
    } catch {
      return [];
    }
  });
}

export const usesOfField = (uses: EntityTypeUse[], field: string): EntityTypeUse[] =>
  uses.filter((use) => use.fields.includes(field));

export interface BreakingChange { message: string; uses: EntityTypeUse[] }

/**
 * What the draft changes under deployed processes: they keep running on the type
 * version they pinned, and cannot be deployed again until their mapping follows.
 */
export function breakingChanges(saved: EntityTypeModel, draft: EntityTypeModel, uses: EntityTypeUse[]): BreakingChange[] {
  if (uses.length === 0) return [];
  const changes: BreakingChange[] = [];
  if (draft.key !== saved.key) changes.push({ message: `the type key "${saved.key}" became "${draft.key}"`, uses });
  for (const field of saved.fields) {
    const users = usesOfField(uses, field.name);
    if (users.length === 0) continue;
    const now = draft.fields.find((candidate) => candidate.name === field.name);
    if (!now) changes.push({ message: `"${field.name}" was removed or renamed`, uses: users });
    else if (now.type !== field.type) changes.push({ message: `"${field.name}" changed from ${field.type} to ${now.type}`, uses: users });
  }
  for (const field of draft.fields) {
    if (!field.required || saved.fields.some((old) => old.name === field.name && old.required)) continue;
    const users = uses.filter((use) => !use.changes && !use.fields.includes(field.name));
    if (users.length > 0) changes.push({ message: `"${field.name}" is now required and not mapped`, uses: users });
  }
  return changes;
}

export const nameUses = (uses: EntityTypeUse[]): string => uses.map((use) => `${use.name} (v${use.version})`).join(', ');
