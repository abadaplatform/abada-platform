package com.abada.engine.entity;

import com.abada.engine.core.ProcessInstance;
import com.abada.engine.core.model.ProcessStatus;
import com.abada.engine.expression.ExpressionEvaluationException;
import com.abada.engine.persistence.PersistenceService;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * The Business Entity of one process instance, at any moment of its life
 * (ADR-004, task B2). While the instance runs the entity is a <em>draft</em>:
 * the mapping evaluated over the variables as they are now, computed on every
 * read and never stored, hashed, signed or numbered. Once the instance has
 * completed it is the sealed entity.
 *
 * <p>Read-only: reading a draft takes no business-key number and writes
 * nothing. Values are checked with the same validator as the seal, so a
 * problem that would refuse the completion shows here first.
 */
@Service
public class InstanceEntityService {
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum State {
        /** The process version creates no entity; it may still have read some. */
        NONE,
        /** The instance has not ended: nothing is signed yet. */
        DRAFT,
        /** The instance completed and version 1 is sealed. */
        SEALED,
        /** The instance ended without sealing (failed, cancelled or ended by its parent). */
        NOT_CREATED
    }

    public enum FieldState {
        /** The mapping gives a value the Entity Type accepts. */
        READY,
        /** The mapping gives nothing yet; {@code problem} says why when it could not be evaluated. */
        WAITING,
        /** The value breaks the Entity Type: completing now would be refused. */
        INVALID
    }

    /**
     * One mapped field. {@code value} is {@code {"$pii": null}} when the caller
     * may not read it. {@code blocking} is true when completing the instance now
     * would be refused because of this field; an optional field without a value
     * never blocks.
     */
    public record DraftField(String name, String type, String label, boolean required, String classification,
            String expression, FieldState state, boolean blocking, JsonNode value, String problem) {}

    /**
     * @param businessKey the sealed key, or for a draft the key as far as it is
     *     known: unset fields keep {@code ${field}} and the sequence shows as
     *     {@code #}, one per digit, because its number is only taken by the seal
     * @param entity the sealed entity, null in every other state
     * @param fields the draft's fields, empty once sealed (read the version instead)
     * @param attached the entity versions the instance read, oldest first, in every state
     * @param created the entities its {@code entity-create} steps sealed, oldest first, in every state
     * @param change the change this instance proposes to an existing entity, null for other processes
     */
    public record InstanceEntity(State state, String typeKey, Integer typeVersion, String businessKey,
            EntityReader.EntitySummary entity, List<DraftField> fields,
            List<EntityAttachService.AttachedEntity> attached, List<EntityAttachService.AttachedEntity> created,
            EntityChangeService.ChangeView change) {}

    private final EntityBindingService bindings;
    private final EntitySealService seals;
    private final EntityReader entities;
    private final PersistenceService persistence;
    private final EntityAttachService attachments;
    private final EntityChangeService changes;
    private final EntityLinks links;

    public InstanceEntityService(EntityBindingService bindings, EntitySealService seals, EntityReader entities,
            PersistenceService persistence, EntityAttachService attachments, EntityChangeService changes,
            EntityLinks links) {
        this.links = links;
        this.bindings = bindings;
        this.seals = seals;
        this.entities = entities;
        this.persistence = persistence;
        this.attachments = attachments;
        this.changes = changes;
    }

    public InstanceEntity read(ProcessInstance instance, boolean revealPii) {
        ProcessDefinitionEntity deployment =
                persistence.findProcessDefinitionByDeploymentId(instance.getProcessDefinitionDeploymentId());
        EntityBindingService.Binding binding = deployment == null ? null
                : bindings.fromJson(deployment.getEntityBinding());
        String projectId = instance.getProjectId();
        var attached = attachments.attached(projectId, instance.getId());
        var created = attachments.created(projectId, instance.getId());
        if (binding == null || binding.changes()) {
            return new InstanceEntity(State.NONE, null, null, null, null, List.of(), attached, created,
                    binding == null ? null : changes.ofInstance(instance, revealPii).orElse(null));
        }

        if (instance.isCompleted()) {
            var sealed = entities.createdBy(projectId, instance.getId());
            if (sealed.isPresent()) {
                return new InstanceEntity(State.SEALED, binding.typeKey(), binding.typeVersion(),
                        sealed.get().businessKey(), sealed.get(), List.of(), attached, created, null);
            }
        }
        if (ended(instance.getStatus())) {
            return new InstanceEntity(State.NOT_CREATED, binding.typeKey(), binding.typeVersion(), null, null,
                    List.of(), attached, created, null);
        }

        EntityBindingService.PinnedType type = bindings.pinned(projectId, binding.typeKey(), binding.typeVersion());
        if (type == null) {
            throw new IllegalStateException("Entity Type '" + binding.typeKey() + "' version "
                    + binding.typeVersion() + " pinned by this process no longer exists");
        }
        JsonNode declared = seals.typeTree(projectId, binding).path("fields");
        Map<String, JsonNode> values = new HashMap<>();
        List<DraftField> fields = new ArrayList<>();
        for (JsonNode field : declared) {
            String expression = binding.mapping().get(field.path("name").asText());
            if (expression != null) {
                fields.add(draft(field, type.document(), expression, instance.getVariables(), values, revealPii,
                        links.in(projectId)));
            }
        }
        return new InstanceEntity(State.DRAFT, binding.typeKey(), binding.typeVersion(),
                keyPreview(type.document().businessKey(), values, instance), null, fields, attached, created, null);
    }

    private static DraftField draft(JsonNode declared, EntityTypeDocument type, String expression,
            Map<String, Object> variables, Map<String, JsonNode> values, boolean revealPii,
            EntityLinks.Resolver links) {
        String name = declared.path("name").asText();
        EntityTypeDocument.Field field = type.field(name);
        boolean hidden = EntitySealService.containsPii(field) && !revealPii;
        FieldState state;
        boolean blocking = false;
        JsonNode value = null;
        String problem = null;
        try {
            Object evaluated = EntitySealService.mapped(field, expression, variables);
            if (evaluated == null) {
                state = FieldState.WAITING;
                blocking = field.required();
            } else {
                // Shown as evaluated when the type refuses it, so the reader sees what is wrong.
                value = JSON.valueToTree(evaluated);
                try {
                    ObjectNode checked = EntityDataValidator.data(JSON.createArrayNode().add(declared),
                            Map.of(name, evaluated), links);
                    value = checked.path(name);
                    values.put(name, value);
                    state = FieldState.READY;
                } catch (EntityDataValidator.Invalid invalid) {
                    state = FieldState.INVALID;
                    blocking = true;
                    // The message may quote the value.
                    problem = hidden ? "The value does not match the Entity Type" : invalid.getMessage();
                }
            }
        } catch (RuntimeException notYet) {
            // At the seal this is an error; while the instance runs, a later step may still set it.
            state = FieldState.WAITING;
            blocking = true;
            problem = hidden ? null : notYet instanceof ExpressionEvaluationException missing ? missing.getReason()
                    : notYet.getMessage();
        }
        if (hidden && value != null) value = JSON.createObjectNode().putNull(EntityReader.PII_MARKER);
        return new DraftField(name, field.type().wireName(), field.label(), field.required(),
                field.classification() == null ? null : field.classification().wireName(), expression, state, blocking,
                value, problem);
    }

    /** Business keys never use pii fields (Entity Type rule), so the preview is safe for every reader. */
    private static String keyPreview(EntityTypeDocument.BusinessKey key, Map<String, JsonNode> values,
            ProcessInstance instance) {
        if (key.fromStartInput() != null) {
            Object input = instance.getVariable(key.fromStartInput());
            if (input == null || input.toString().isBlank()) return "${" + key.fromStartInput() + "}";
            return EntitySealService.keyText(input);
        }
        StringBuilder preview = new StringBuilder();
        for (EntityTypeDocument.KeyPart part : key.parts()) {
            switch (part) {
                case EntityTypeDocument.Literal literal -> preview.append(literal.text());
                case EntityTypeDocument.FieldRef ref -> {
                    JsonNode value = values.get(ref.field());
                    preview.append(value == null ? "${" + ref.field() + "}" : EntitySealService.keyText(value));
                }
                case EntityTypeDocument.Sequence sequence -> preview.append("#".repeat(sequence.digits()));
            }
        }
        return preview.toString();
    }

    private static boolean ended(ProcessStatus status) {
        return status == ProcessStatus.COMPLETED || status == ProcessStatus.FAILED
                || status == ProcessStatus.CANCELLED;
    }
}
