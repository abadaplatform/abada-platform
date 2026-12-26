import { useEffect, useState } from 'react';
import { ProjectAPI, type ProjectTreeNode } from '@/api/projects';
import { readEntityType, type EntityTypeModel } from '@/lib/entity/entityTypeModel';

/** Dragging a field of the entity type onto the form. */
export const DRAG_ENTITY = 'application/x-abada-form-entity';

const decode = (content: string): string =>
  new TextDecoder().decode(Uint8Array.from(atob(content), (char) => char.charCodeAt(0)));

const flatten = (nodes: ProjectTreeNode[]): ProjectTreeNode[] => nodes.flatMap((node) => [node, ...flatten(node.children ?? [])]);

/** The project's entity types; `types` is null until they are read. */
export function useProjectEntityTypes(projectId?: string): { types: EntityTypeModel[] | null; failed: boolean } {
  const [state, setState] = useState<{ types: EntityTypeModel[] | null; failed: boolean }>({ types: null, failed: false });
  useEffect(() => {
    if (!projectId) return;
    let current = true;
    void (async () => {
      try {
        // A resource row carries its resource kind in `status`.
        const nodes = flatten(await ProjectAPI.tree(projectId))
          .filter((node) => node.kind === 'RESOURCE' && node.status === 'ENTITY_TYPE');
        const resources = await Promise.all(nodes.map((node) => ProjectAPI.getResource(projectId, node.id)));
        const types = resources.map((resource) => readEntityType(decode(resource.contentBase64)).model)
          .filter((model): model is EntityTypeModel => model !== undefined);
        if (current) setState({ types, failed: false });
      } catch {
        if (current) setState({ types: null, failed: true });
      }
    })();
    return () => { current = false; };
  }, [projectId]);
  return state;
}
