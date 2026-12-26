import { describe, expect, it } from 'vitest';
import type { WorkflowFile } from '@/types';
import { deriveDefaultPayload } from './liveRun';

const workflow = (expr: string, variables?: WorkflowFile['variables']) => ({
  variables, nodes: [{ id: 'risk', type: 'dmn', dmnConfig: { inputs: [{ name: 'income', expr, type: 'STRING' }] } }],
}) as unknown as WorkflowFile;

describe('starter payload', () => {
  it('fills undeclared decision inputs as before', () => {
    expect(deriveDefaultPayload(workflow('${order.region}'))).toEqual({ order: { region: 'EU' } });
  });

  it('leaves out a declared variable that a step of the process writes', () => {
    expect(deriveDefaultPayload(workflow('${monthly_income}', [{ name: 'monthly_income', type: 'number' }]))).toEqual({});
  });

  it('gives a required start input a value of its declared type', () => {
    expect(deriveDefaultPayload(workflow('${amount}', [{ name: 'amount', type: 'number', required: true }])))
      .toEqual({ amount: 14200 });
  });
});
