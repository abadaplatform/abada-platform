import { LineCounter, isMap, isScalar, parseDocument } from 'yaml';
import { edit, patchAt } from '@/lib/entity/entityTypeModel';
import { POLICY_ORDER, type ToolPolicy } from '@/lib/apl/toolServers';

/**
 * The tool server editor's document. As in the Entity Type editor, the YAML text
 * is the only state: the form reads a model from it and writes each change back.
 * The engine validates on save (`tool-server-v1.schema.json` and its rules).
 */

export type Idempotency = 'key' | 'none';

export interface ServerTool {
  name: string;
  policy: ToolPolicy;
  description: string;
  idempotency?: Idempotency;
  approvers: string[];
  approvalSlaHours?: number;
}

export interface ToolServerModel {
  name: string;
  description: string;
  url: string;
  credential: string;
  tools: ServerTool[];
}

export type ToolServerRead =
  | { model: ToolServerModel; error?: undefined }
  /** `line` is zero-based. */
  | { model?: undefined; error: string; line: number };

const SERVER_NAME = /^[a-z][a-z0-9_-]{0,63}$/;
const TOOL_NAME = /^[A-Za-z0-9_.-]{1,128}$/;

const record = (value: unknown): Record<string, unknown> =>
  (value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {});
const text = (value: unknown): string => (value === undefined || value === null || typeof value === 'object' ? '' : String(value));

/** The first syntax error of a YAML text, or null. */
export function yamlProblem(source: string): { message: string; line: number } | null {
  const problem = parseDocument(source, { lineCounter: new LineCounter() }).errors[0];
  return problem ? {
    message: problem.message.split('\n')[0].replace(/ at line \d+, column \d+:?$/, ''),
    line: (problem.linePos?.[0].line ?? 1) - 1,
  } : null;
}

export function readToolServer(source: string): ToolServerRead {
  const problem = yamlProblem(source);
  if (problem) return { error: problem.message, line: problem.line };
  const doc = parseDocument(source);
  if (!isMap(doc.contents)) return { error: 'A tool server is a YAML mapping (name, transport, url, tools)', line: 0 };
  if (doc.has('tools') && !isMap(doc.get('tools', true))) return { error: '"tools" must be a mapping of tool names', line: 0 };
  let root: Record<string, unknown>;
  try {
    root = record(doc.toJS());
  } catch (reason) {
    return { error: reason instanceof Error ? reason.message : String(reason), line: 0 };
  }
  return { model: {
    name: text(root.name),
    description: text(root.description),
    url: text(root.url),
    credential: text(root.credential),
    tools: Object.entries(record(root.tools)).map(([name, value]) => {
      const raw = record(value);
      return {
        name,
        policy: POLICY_ORDER.includes(raw.policy as ToolPolicy) ? raw.policy as ToolPolicy : 'read',
        description: text(raw.description),
        idempotency: raw.idempotency === 'key' || raw.idempotency === 'none' ? raw.idempotency : undefined,
        approvers: Array.isArray(raw.approvers) ? raw.approvers.map(text) : [],
        approvalSlaHours: typeof raw.approval_sla_hours === 'number' ? raw.approval_sla_hours : undefined,
      };
    }),
  } };
}

/** What is still to fill in. The engine checks the whole document on save. */
export function toolServerProblems(model: ToolServerModel): string[] {
  const problems: string[] = [];
  if (!SERVER_NAME.test(model.name)) problems.push('Give the server a name: lowercase letters, digits, "-" or "_", starting with a letter.');
  if (!/^https?:\/\/[^/\s]+/i.test(model.url)) problems.push('Give the address of the MCP server, starting with https://.');
  if (model.tools.length === 0) problems.push('Add at least one tool: agents can use only the tools listed here.');
  model.tools.filter((tool) => !TOOL_NAME.test(tool.name))
    .forEach((tool) => problems.push(`"${tool.name}" is not a tool name: use letters, digits, ".", "-" or "_".`));
  return problems;
}

/** Name and address are required: they stay, empty, where they are; the others go away when emptied. */
export const patchServer = (source: string, patch: Partial<Record<'name' | 'description' | 'url' | 'credential', string>>): string =>
  edit(source, (doc) => Object.entries(patch).forEach(([key, value]) => {
    if (!value && key !== 'name' && key !== 'url') {
      doc.deleteIn([key]);
      return;
    }
    // An empty text is written as ""; once filled in, it does not keep the quotes.
    const current = doc.getIn([key], true);
    if (isScalar(current) && current.value === '') current.type = undefined;
    doc.setIn([key], value);
  }));

export function addTool(source: string, model: ToolServerModel): string {
  const taken = model.tools.map((tool) => tool.name);
  let name = 'new_tool';
  for (let n = 2; taken.includes(name); n++) name = `new_tool_${n}`;
  return edit(source, (doc) => {
    // `tools: {}` or a missing entry is replaced, so the first tool is not written inside braces.
    if (taken.length === 0) doc.setIn(['tools'], doc.createNode({ [name]: { policy: 'read' } }));
    else doc.setIn(['tools', name], doc.createNode({ policy: 'read' }));
  });
}

export const removeTool = (source: string, name: string): string => edit(source, (doc) => { doc.deleteIn(['tools', name]); });

/** Renames a tool in place. A name another tool has is refused, because it would hide that tool. */
export const renameTool = (source: string, model: ToolServerModel, from: string, to: string): string => {
  if (from === to || model.tools.some((tool) => tool.name === to)) return source;
  return edit(source, (doc) => {
    const tools = doc.get('tools', true);
    if (!isMap(tools)) return;
    const pair = tools.items.find((item) => String(isScalar(item.key) ? item.key.value : item.key) === from);
    if (pair) pair.key = doc.createNode(to);
  });
};

export const patchTool = (source: string, name: string, patch: Record<string, unknown>): string => patchAt(source, ['tools', name], patch);

/** Sets the policy and drops or adds the entries the engine forbids or requires with it. */
export const setToolPolicy = (source: string, tool: ServerTool, policy: ToolPolicy): string => patchTool(source, tool.name, {
  policy,
  // Without knowing the server, assume it cannot recognise a repeated call: nothing is then sent twice.
  idempotency: policy === 'read' ? undefined : tool.idempotency ?? 'none',
  ...(policy !== 'approval_required' && { approvers: undefined, approval_sla_hours: undefined }),
});

export const newToolServerSource = (): string => `name: ""
transport: streamable-http
url: ""
tools: {}
`;

export const toolServerFileName = (name: string): string => `${name}.yaml`;
