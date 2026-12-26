import { describe, expect, it } from 'vitest';
import {
  type ToolServerModel, addTool, newToolServerSource, patchServer, patchTool, readToolServer, removeTool, renameTool, setToolPolicy, toolServerProblems,
} from './toolServerModel';
import payments from '../../../../examples/apl/tool-servers/payments.yaml?raw';

const model = (source: string): ToolServerModel => readToolServer(source).model!;

describe('tool server model', () => {
  it('builds a complete server from the blank one', () => {
    let source = newToolServerSource();
    expect(toolServerProblems(model(source))).toHaveLength(3);
    source = patchServer(source, { name: 'crm', url: 'https://crm.example.com/mcp' });
    source = addTool(source, model(source));
    source = renameTool(source, model(source), 'new_tool', 'update_lead');
    source = setToolPolicy(source, model(source).tools[0], 'approval_required');
    source = patchTool(source, 'update_lead', { approvers: ['sales'], approval_sla_hours: 4 });
    expect(toolServerProblems(model(source))).toEqual([]);
    expect(source).toBe(`name: crm
transport: streamable-http
url: https://crm.example.com/mcp
tools:
  update_lead:
    policy: approval_required
    idempotency: none
    approvers: [ sales ]
    approval_sla_hours: 4
`);
  });

  it('drops what a read tool may not carry, and keeps the comments', () => {
    const next = setToolPolicy(payments, model(payments).tools[1], 'read');
    expect(model(next).tools[1]).toEqual({ name: 'refund', policy: 'read', description: '', idempotency: undefined, approvers: [], approvalSlaHours: undefined });
    expect(next).toContain('# Refunds move money');
    expect(next).toContain('  get_order: { policy: read }');
  });

  it('never lets a rename hide another tool, and keeps the order', () => {
    expect(renameTool(payments, model(payments), 'refund', 'get_order')).toBe(payments);
    expect(model(renameTool(payments, model(payments), 'get_order', 'find_order')).tools.map((tool) => tool.name)).toEqual(['find_order', 'refund']);
  });

  it('keeps an emptied name in place, and reads a server without tools', () => {
    expect(patchServer(payments, { name: '' })).toContain('name: ""\ndescription: Orders and refunds');
    const none = removeTool(removeTool(payments, 'refund'), 'get_order');
    expect(model(none).tools).toEqual([]);
    expect(model(addTool(none, model(none))).tools).toHaveLength(1);
  });

  it('says where the YAML stops reading', () => {
    expect(readToolServer('name: a\ntools: [')).toMatchObject({ line: 1 });
    expect(readToolServer('tools: [a]').error).toContain('mapping');
  });
});
