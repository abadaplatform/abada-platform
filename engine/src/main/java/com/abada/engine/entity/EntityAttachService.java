package com.abada.engine.entity;

import com.abada.engine.core.ActivityHistoryService;
import com.abada.engine.core.EntityAttacher;
import com.abada.engine.core.ProcessInstance;
import com.abada.engine.core.exception.ProcessEngineException;
import com.abada.engine.core.model.EntityCreateMeta;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Attaches sealed Business Entities to instances in read mode (ADR-004
 * decision 8, task B3), at start or at an {@code entity-attach} node, and
 * hands over the ones {@code entity-create} nodes seal. The
 * version is pinned when it is read: {@code entity_links} keeps it as
 * {@code READ_BY}, so a later version never changes what the instance saw.
 *
 * <p>An entity whose stored versions no longer verify is refused, so an edited
 * row never feeds a process. {@code pii} fields never enter the instance
 * variables, which are stored in clear and would outlive the erasure of the
 * entity's data key; they are read from the entity itself by members who may.
 */
@Service
public class EntityAttachService {
    public static final String ATTACHED_EVENT = "ENTITY_ATTACHED";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String READ_BY = "READ_BY";
    private static final String CREATED_BY = "CREATED_BY";

    /**
     * An entity version an instance read, or created at a step. {@code activityId}
     * is null when it was attached at start; {@code headVersion} is the entity's version today.
     */
    public record AttachedEntity(String entityId, String typeKey, String businessKey, int version, int headVersion,
            String activityId, Instant attachedAt) {}

    private final EntityReader entities;
    private final EntitySealService seals;
    private final ActivityHistoryService history;
    private final JdbcTemplate jdbc;

    public EntityAttachService(EntityReader entities, EntitySealService seals, ActivityHistoryService history,
            JdbcTemplate jdbc) {
        this.seals = seals;
        this.entities = entities;
        this.history = history;
        this.jdbc = jdbc;
    }

    /**
     * Attaches the current version of the project's entities, or the one a link
     * names, and creates new ones, in the caller's transaction.
     */
    public EntityAttacher current(String projectId) {
        return new EntityAttacher() {
            @Override
            public Attached attach(String typeKey, String businessKey, Integer version) {
                EntityReader.EntitySummary entity = find(projectId, typeKey, businessKey);
                return pinned(projectId, entity, version == null ? entity.headVersion() : version);
            }

            @Override
            public Attached create(ProcessInstance instance, EntityCreateMeta node) {
                EntitySealService.Sealed sealed;
                try {
                    sealed = seals.create(instance, node.id());
                } catch (ProcessEngineException refused) {
                    throw new RefusedException(refused.getMessage());
                }
                return pinned(projectId, entities.find(projectId, sealed.entityId()).orElseThrow(), 1);
            }
        };
    }

    /**
     * Attaches the versions {@code instanceId} read, in the order it read them;
     * the last one answers any further read. An entity it never read is refused:
     * a replay does not guess what the process would have seen. A step that
     * creates an entity gets the one the original created there; nothing is sealed.
     */
    public EntityAttacher replay(String projectId, String instanceId) {
        Map<String, Deque<Integer>> versions = new HashMap<>();
        for (AttachedEntity read : attached(projectId, instanceId)) {
            versions.computeIfAbsent(read.entityId(), id -> new ArrayDeque<>()).add(read.version());
        }
        Map<String, Deque<String>> created = new HashMap<>();
        for (AttachedEntity entity : created(projectId, instanceId)) {
            created.computeIfAbsent(entity.activityId(), id -> new ArrayDeque<>()).add(entity.entityId());
        }
        return new EntityAttacher() {
            @Override
            public Attached attach(String typeKey, String businessKey, Integer version) {
                EntityReader.EntitySummary entity = find(projectId, typeKey, businessKey);
                Deque<Integer> read = versions.get(entity.id());
                if (read == null) {
                    throw new RefusedException("the original instance did not read entity '" + businessKey
                            + "' of type '" + typeKey + "'");
                }
                return pinned(projectId, entity, read.size() > 1 ? read.poll() : read.peek());
            }

            @Override
            public Attached create(ProcessInstance instance, EntityCreateMeta node) {
                Deque<String> ids = created.getOrDefault(node.id(), new ArrayDeque<>());
                EntityReader.EntitySummary entity = ids.isEmpty() ? null
                        : entities.find(projectId, ids.poll()).orElse(null);
                if (entity == null || !entity.typeKey().equals(node.typeKey())) {
                    throw new RefusedException("the original instance created no entity of type '" + node.typeKey()
                            + "' at this step");
                }
                return pinned(projectId, entity, 1);
            }
        };
    }

    /** Writes the lineage and the audit entry of what the instance attached or created in this command. */
    public void record(ProcessInstance instance) {
        for (ProcessInstance.EntityRead read : instance.takeEntityReads()) {
            EntityAttacher.Attached attached = read.attached();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("entityId", attached.entityId());
            details.put("typeKey", attached.typeKey());
            details.put("businessKey", attached.businessKey());
            details.put("version", attached.version());
            if (read.created()) {
                // Its lineage was written with the seal.
                details.put("chainSha256", jdbc.queryForObject("SELECT chain_sha256 FROM entity_versions"
                        + " WHERE entity_id = ? AND version = 1", String.class, attached.entityId()));
                history.record("ENTITY_SEALED", instance, read.activityId(), details);
                continue;
            }
            jdbc.update("INSERT INTO entity_links (project_id, entity_id, version, instance_id, activity_id, role,"
                    + " attached_at) VALUES (?, ?, ?, ?, ?, ?, ?)", instance.getProjectId(), attached.entityId(),
                    attached.version(), instance.getId(), read.activityId(), READ_BY, Timestamp.from(Instant.now()));
            history.record(ATTACHED_EVENT, instance, read.activityId(), details);
        }
    }

    /** What an instance read, oldest first. */
    public List<AttachedEntity> attached(String projectId, String instanceId) {
        return linked(projectId, instanceId, READ_BY, "");
    }

    /** What an instance created at its {@code entity-create} steps, oldest first; not what its completion sealed. */
    public List<AttachedEntity> created(String projectId, String instanceId) {
        return linked(projectId, instanceId, CREATED_BY, " AND l.activity_id IS NOT NULL");
    }

    private List<AttachedEntity> linked(String projectId, String instanceId, String role, String condition) {
        return jdbc.query("SELECT l.entity_id, e.type_key, e.business_key, l.version, e.head_version, l.activity_id,"
                + " l.attached_at FROM entity_links l JOIN entities e ON e.id = l.entity_id"
                + " WHERE l.project_id = ? AND l.instance_id = ? AND l.role = ?" + condition + " ORDER BY l.id",
                (row, index) -> new AttachedEntity(row.getString(1), row.getString(2), row.getString(3),
                        row.getInt(4), row.getInt(5), row.getString(6), row.getTimestamp(7).toInstant()),
                projectId, instanceId, role);
    }

    /** The business key an instance started on, when it started on an entity of this type. */
    public Optional<String> startKey(String projectId, String instanceId, String typeKey) {
        return attached(projectId, instanceId).stream()
                .filter(read -> read.activityId() == null && read.typeKey().equals(typeKey))
                .map(AttachedEntity::businessKey).findFirst();
    }

    private EntityReader.EntitySummary find(String projectId, String typeKey, String businessKey) {
        EntityReader.EntitySummary entity = entities.list(projectId, typeKey, businessKey, 0, 1).stream().findFirst()
                .orElseThrow(() -> new EntityAttacher.RefusedException("no entity of type '" + typeKey
                        + "' has the business key '" + businessKey + "' in this project"));
        if ("ERASED".equals(entity.status())) {
            throw new EntityAttacher.RefusedException("entity '" + businessKey + "' of type '" + typeKey
                    + "' was erased");
        }
        return entity;
    }

    private EntityAttacher.Attached pinned(String projectId, EntityReader.EntitySummary entity, int version) {
        if (!entities.verify(projectId, entity.id()).map(EntityReader.Verification::valid).orElse(false)) {
            throw new EntityAttacher.RefusedException("entity '" + entity.businessKey() + "' of type '"
                    + entity.typeKey() + "' failed its integrity check; verify it before using it");
        }
        JsonNode content = entities.version(projectId, entity.id(), version, false).orElseThrow(() ->
                new EntityAttacher.RefusedException("version " + version + " of entity '" + entity.businessKey()
                        + "' does not exist")).content();
        Map<String, Object> data = new LinkedHashMap<>();
        for (Iterator<Map.Entry<String, JsonNode>> fields = content.path("data").fields(); fields.hasNext();) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getValue().has(EntityReader.PII_MARKER)) continue;
            data.put(field.getKey(), JSON.convertValue(field.getValue(), new TypeReference<Object>() {}));
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", entity.id());
        value.put("type", entity.typeKey());
        value.put("key", entity.businessKey());
        value.put("version", version);
        value.put("data", data);
        return new EntityAttacher.Attached(entity.id(), entity.typeKey(), entity.businessKey(), version, value);
    }
}
