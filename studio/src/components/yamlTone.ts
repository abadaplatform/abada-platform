import type { YamlTokenKind } from '@/lib/apl/yamlTokens';
import { VALUE_TONE } from '@/components/json/jsonLayout';

/** The colour of each kind of YAML token, wherever YAML is shown. */
export const YAML_TONE: Record<YamlTokenKind, string> = {
  key: 'text-amethyst-light',
  punct: 'text-sand-dim',
  string: VALUE_TONE.string,
  number: VALUE_TONE.number,
  boolean: VALUE_TONE.boolean,
  null: VALUE_TONE.null,
  expression: 'text-mineral-teal-bright',
  comment: 'italic text-moss',
  text: '',
};
