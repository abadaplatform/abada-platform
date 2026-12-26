package com.abada.engine.api;

import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.IdempotencyService;
import com.abada.engine.entity.EntityChangeService;
import com.abada.engine.entity.EntityReader;
import com.abada.engine.entity.EntitySigningKeys;
import com.abada.engine.persistence.entity.ProjectMemberEntity;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.project.ProjectAccessService;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Business Entities of a project (ADR-004, tasks B2 and B4). Entities are
 * created by sealing processes and changed by change requests: there is no
 * route that writes an entity directly.
 *
 * <p>Any project member may list, read and verify. {@code pii} fields are
 * returned decrypted only to members holding OPERATOR, MAINTAINER or OWNER;
 * others see the stored {@code {"$pii": "…"}} ciphertext, which is also what
 * the hashes cover.
 */
@RestController
@RequestMapping("/v1/projects/{projectId}/entities")
public class ProjectEntityController {
    private static final Role[] READERS = Role.values();
    private static final Set<Role> PII_READERS = Set.of(Role.OPERATOR, Role.MAINTAINER, Role.OWNER);

    private final EntityReader entities;
    private final EntitySigningKeys keys;
    private final ProjectAccessService access;
    private final EntityChangeService changes;
    private final AbadaEngine engine;
    private final IdempotencyService idempotency;

    public ProjectEntityController(EntityReader entities, EntitySigningKeys keys, ProjectAccessService access,
            EntityChangeService changes, AbadaEngine engine, IdempotencyService idempotency) {
        this.changes = changes;
        this.engine = engine;
        this.idempotency = idempotency;
        this.entities = entities;
        this.keys = keys;
        this.access = access;
    }

    @GetMapping
    public List<EntityReader.EntitySummary> list(@PathVariable String projectId,
            @RequestParam(required = false) String type, @RequestParam(required = false) String key,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        access.require(projectId, READERS);
        return entities.list(projectId, type, key, Math.max(page, 0), Math.min(Math.max(size, 1), 100));
    }

    @GetMapping("/{entityId}")
    public EntityReader.EntitySummary get(@PathVariable String projectId, @PathVariable String entityId) {
        access.require(projectId, READERS);
        return entity(projectId, entityId);
    }

    @GetMapping("/{entityId}/versions/{version}")
    public EntityReader.EntityVersion version(@PathVariable String projectId, @PathVariable String entityId,
            @PathVariable int version) {
        access.require(projectId, READERS);
        return entities.version(projectId, entityId, version, mayReadPii(access, projectId))
                .orElseThrow(() -> notFound("Entity version not found: " + entityId + " v" + version));
    }

    /** Recomputes hashes, chain and signatures of every version from what is stored. */
    @GetMapping("/{entityId}/verify")
    public EntityReader.Verification verify(@PathVariable String projectId, @PathVariable String entityId) {
        access.require(projectId, READERS);
        return entities.verify(projectId, entityId).orElseThrow(() -> notFound("Entity not found: " + entityId));
    }

    /** The fields that differ between two versions of the entity. */
    @GetMapping("/{entityId}/diff")
    public EntityChangeService.VersionDiff diff(@PathVariable String projectId, @PathVariable String entityId,
            @RequestParam int from, @RequestParam int to) {
        access.require(projectId, READERS);
        return changes.diff(projectId, entityId, from, to, mayReadPii(access, projectId)).orElseThrow(() ->
                notFound("Entity " + entityId + " does not have both versions " + from + " and " + to));
    }

    /** The deployed processes that can change this entity, with the fields each one can change. */
    @GetMapping("/{entityId}/change-processes")
    public List<EntityChangeService.ChangeProcessOption> changeProcesses(@PathVariable String projectId,
            @PathVariable String entityId) {
        access.require(projectId, READERS);
        return changes.processes(projectId, entity(projectId, entityId).typeKey());
    }

    /** Every change asked for this entity, newest first, whatever became of it. */
    @GetMapping("/{entityId}/change-requests")
    public List<EntityChangeService.ChangeSummary> changeRequests(@PathVariable String projectId,
            @PathVariable String entityId) {
        access.require(projectId, READERS);
        entity(projectId, entityId);
        return changes.list(projectId, entityId);
    }

    @GetMapping("/{entityId}/change-requests/{requestId}")
    public EntityChangeService.ChangeView changeRequest(@PathVariable String projectId, @PathVariable String entityId,
            @PathVariable String requestId) {
        access.require(projectId, READERS);
        return changes.find(projectId, entityId, requestId, mayReadPii(access, projectId))
                .orElseThrow(() -> notFound("Change request not found: " + requestId));
    }

    /** What to start: a change process of the entity's type, with its start variables. */
    public record OpenChange(String process, Map<String, Object> variables) {}

    public record OpenedChange(String changeRequestId, String processInstanceId) {}

    /** Starts a change process on this entity; the same as starting that process with its {@code entityKey}. */
    @PostMapping("/{entityId}/change-requests")
    public OpenedChange openChange(@PathVariable String projectId, @PathVariable String entityId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody OpenChange body) {
        access.requireActive(projectId, Role.OPERATOR);
        EntityReader.EntitySummary entity = entity(projectId, entityId);
        if (changes.processes(projectId, entity.typeKey()).stream()
                .noneMatch(option -> option.key().equals(body.process()))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, ApiErrorCode.ENGINE_COMMAND_REJECTED, "'"
                    + body.process() + "' is not a deployed change process of Entity Type '" + entity.typeKey() + "'");
        }
        Map<String, Object> variables = body.variables() == null ? Map.of() : body.variables();
        String actor = IdentityContext.get().map(Identity::username).orElse("system");
        return idempotency.execute(idempotencyKey, "entity.change.open", Map.of("projectId", projectId, "entityId",
                entityId, "process", body.process(), "actor", actor, "variables", variables),
                new TypeReference<OpenedChange>() {}, () -> {
                    String instance = engine.startProcess(projectId, body.process(), actor, variables,
                            entity.businessKey()).getId();
                    return new OpenedChange(changes.requestOf(projectId, instance).orElseThrow(), instance);
                });
    }

    /** The public signing keys, for verifiers outside Abada. Private parts never leave the engine. */
    @GetMapping("/signing-keys")
    public List<EntitySigningKeys.PublicSigningKey> signingKeys(@PathVariable String projectId) {
        access.require(projectId, READERS);
        return keys.publicKeys();
    }

    /** Whether the caller reads {@code pii} fields decrypted in this project. */
    static boolean mayReadPii(ProjectAccessService access, String projectId) {
        ProjectMemberEntity member = access.membership(projectId);
        return member != null && member.getRoles().stream().anyMatch(PII_READERS::contains);
    }

    private EntityReader.EntitySummary entity(String projectId, String entityId) {
        return entities.find(projectId, entityId).orElseThrow(() -> notFound("Entity not found: " + entityId));
    }

    private static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, ApiErrorCode.RESOURCE_NOT_FOUND, message);
    }
}
