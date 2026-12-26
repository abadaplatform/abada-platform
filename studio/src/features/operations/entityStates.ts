/**
 * The words for an entity's life, in one place. There is one concept, the
 * entity, in one of two states: a draft while its process runs, sealed
 * (signed, unchangeable) once the process has ended.
 */
export const ENTITY_STATES = {
  DRAFT: {
    label: 'Draft',
    hint: 'Not signed yet. It fills in as the process runs and is sealed when the process ends.',
  },
  SEALED: { label: 'Sealed', hint: 'Signed when the process ended. It can no longer be edited.' },
} as const;

export type EntityLifeState = keyof typeof ENTITY_STATES;
