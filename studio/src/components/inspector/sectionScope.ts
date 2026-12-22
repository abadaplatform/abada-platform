import { createContext } from 'react';

/** The node kind whose sections are shown; scopes the remembered open/closed state of each section. */
export const SectionScope = createContext('node');

/**
 * The one section to show, as a page of its own (the agent dialog's tabs);
 * `null` shows every section as a foldable group.
 */
export const ActiveSection = createContext<string | null>(null);

/** True where the fields only show values: sections stay open, because a disabled fieldset disables their headings too. */
export const ReadOnlyFields = createContext(false);
