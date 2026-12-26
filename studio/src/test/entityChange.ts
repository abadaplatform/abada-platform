import type { ChangeFieldDTO, EntityChangeDTO } from '@/api/engine';

export const changeField = (patch: Partial<ChangeFieldDTO>): ChangeFieldDTO => ({
  name: 'risk_level', label: null, type: 'enum', required: false, classification: 'sensitive', changed: true,
  before: 'medium', after: 'high', problem: null, ...patch,
});

export const entityChange = (patch: Partial<EntityChangeDTO> = {}): EntityChangeDTO => ({
  id: 'c1', status: 'OPEN', detail: null, entityId: 'e1', typeKey: 'customer_file', businessKey: 'CF-CD-000001',
  baseVersion: 1, committedVersion: null, processKey: 'risk_review', instanceId: 'inst-2', requestedBy: 'alice',
  openedAt: '2026-12-26T10:00:00Z', closedAt: null, reason: 'New sanctions list', approvalsNeeded: 2, fourEyes: true,
  approvals: [{ user: 'bob', activityId: 'first', at: '2026-12-26T11:00:00Z' }], proposedBy: ['risk-agent'],
  fields: [changeField({})], digest: 'd1', ...patch,
});
