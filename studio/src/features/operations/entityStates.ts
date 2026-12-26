/**
 * The words for an entity's life, in one place. There is one concept, the
 * entity, in one of two states: a draft while its process runs, sealed
 * (signed) once the process has ended. A sealed entity is never edited: an
 * approved change adds a new signed version.
 */
export const ENTITY_STATES = {
  DRAFT: {
    label: 'Draft',
    hint: 'Not signed yet. It fills in as the process runs and is sealed when the process ends.',
  },
  SEALED: { label: 'Sealed', hint: 'Signed. It is never edited: an approved change adds a new version.' },
} as const;

/** The words for a change request, in one place. */
export const CHANGE_STATES = {
  OPEN: { label: 'In progress', tone: 'border-saffron/50 text-saffron' },
  COMMITTED: { label: 'Applied', tone: 'border-mineral-teal/40 text-mineral-teal-bright' },
  REJECTED: { label: 'Rejected', tone: 'border-desert-rose/50 text-desert-rose' },
  ABANDONED: { label: 'Not applied', tone: 'border-hairline-strong text-sand' },
} as const;

export type EntityLifeState = keyof typeof ENTITY_STATES;
