import { afterEach, describe, expect, it, vi } from 'vitest';

const respond = vi.hoisted(() => vi.fn());
vi.mock('@/api/authenticatedFetch', async (original) => ({
  ...(await original<typeof import('@/api/authenticatedFetch')>()), authenticatedFetch: respond,
}));

import { DeploymentRefusedError, ProjectAPI } from './projects';

const issue = (message: string, severity = 'ERROR') => ({ code: 'ABADA-FORM-002', severity, message, elementId: 'identify' });
const refuse = (body: unknown, status = 400) =>
  respond.mockResolvedValue(new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } }));
const deploy = () => ProjectAPI.deployDocument('p1', { documentId: 'd1', revision: 3 } as never).catch((error) => error);

afterEach(() => respond.mockReset());

describe('a deployment the engine refuses', () => {
  it('says why, and keeps every issue for the log', async () => {
    const issues = [issue('may be blank', 'WARNING'), issue('min -100 accepts values the entity refuses'), issue('unknown field')];
    refuse({ code: 'BPMN_VALIDATION_FAILED', message: 'Process definition validation failed', details: { issues } });

    const error = await deploy();

    expect(error).toBeInstanceOf(DeploymentRefusedError);
    expect(error.message).toBe('Deployment refused: min -100 accepts values the entity refuses (and 1 more; see the log panel)');
    expect(error.issues).toEqual(issues);
  });

  it('keeps the plain message for any other error', async () => {
    refuse({ code: 'CONFLICT', message: 'The document changed' }, 409);

    const error = await deploy();

    expect(error).not.toBeInstanceOf(DeploymentRefusedError);
    expect(error.message).toContain('The document changed');
  });
});
