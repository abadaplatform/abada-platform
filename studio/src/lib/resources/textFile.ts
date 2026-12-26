import { yamlProblem } from './toolServerModel';

const TYPES: Record<string, string> = {
  json: 'application/json', yaml: 'application/yaml', yml: 'application/yaml', md: 'text/markdown',
  csv: 'text/csv', xml: 'application/xml', html: 'text/html', txt: 'text/plain',
};

const extensionOf = (name: string): string => (name.includes('.') ? name.split('.').pop()!.toLowerCase() : '');

/** The content type of a text file from its name; undefined when the extension is not a known text format. */
export const textTypeOf = (name: string): string | undefined => TYPES[extensionOf(name.trim())];

export const isTextType = (contentType: string | null | undefined): boolean =>
  !contentType || contentType.startsWith('text/') || /json|yaml|xml|csv/.test(contentType);

/** `line` is zero-based, and absent when the browser does not say where. */
export interface TextProblem { message: string; line?: number }

/** Why a JSON or YAML file does not parse, or null. Other formats are not checked. */
export function textProblem(contentType: string, source: string): TextProblem | null {
  if (!source.trim()) return null;
  if (contentType.includes('yaml')) return yamlProblem(source);
  if (!contentType.includes('json')) return null;
  try {
    JSON.parse(source);
    return null;
  } catch (reason) {
    const text = reason instanceof Error ? reason.message : String(reason);
    const position = /position (\d+)/.exec(text);
    const line = position ? source.slice(0, Number(position[1])).split('\n').length - 1 : yamlProblem(source)?.line;
    // Browsers add an excerpt of the file or the position; the editor shows both already.
    const message = text.replace(/, (\.\.\.)?"[\s\S]*$/, '').replace(/ (in JSON )?at position [\s\S]*$/, '').split('\n')[0];
    return { message, ...(line !== undefined && { line }) };
  }
}
