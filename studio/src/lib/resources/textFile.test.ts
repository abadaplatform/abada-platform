import { describe, expect, it } from 'vitest';
import { textProblem, textTypeOf } from './textFile';

describe('text files', () => {
  it('takes the format from the name', () => {
    expect(textTypeOf('claim.schema.json')).toBe('application/json');
    expect(textTypeOf('Notes.MD')).toBe('text/markdown');
    expect(textTypeOf('scan.pdf')).toBeUndefined();
    expect(textTypeOf('json')).toBeUndefined();
  });

  it('finds the line that does not parse, for JSON and YAML only', () => {
    expect(textProblem('application/json', '{\n  "a": 1\n}')).toBeNull();
    expect(textProblem('application/json', '{\n  "a": 1\n  "b": 2\n}')).toMatchObject({ line: 2 });
    // The browser quotes the file, line breaks included, in this one.
    expect(textProblem('application/json', '{\n  "type": "object",\n  "a": \n}')?.message).toBe("Unexpected token '}'");
    expect(textProblem('application/yaml', 'a: 1\nb: [')).toMatchObject({ line: 1 });
    expect(textProblem('text/plain', '{')).toBeNull();
  });
});
