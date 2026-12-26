package com.abada.engine.entity;

import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.bpmn.compatibility.ValidationSeverity;
import com.abada.engine.core.model.EntityAttachMeta;
import com.abada.engine.core.model.EntityBindingMeta;
import com.abada.engine.core.model.EntityCreateMeta;
import com.abada.engine.core.model.ParsedProcessDefinition;
import com.abada.engine.forms.FormSnapshotService;
import com.abada.engine.parser.AplParser;
import com.abada.engine.persistence.PersistenceService;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Deployment side of Business Entities (ADR-004, task B2). When a process
 * declares {@code metadata.entity}, its deployment checks the mapping against
 * the project's Entity Type and pins an immutable copy of that type
 * ({@code entity_types}, a new version only when the document changed), so
 * editing the type never changes what a deployed process seals.
 *
 * <p>Checks: the type exists in the project; every mapped name is a declared
 * top-level field; every required field is mapped or filled by a linked form
 * field (which needs no mapping: {@code ${variable}} is pinned for it); a mapping that reads one
 * declared variable ({@code ${name}}) has a compatible declared type. A change
 * process the type lists but the project has not deployed is a warning.
 *
 * <p>A process in {@code change} mode (B4) must be listed by the type, fills
 * only the fields listed for it, and has enough approving steps for the most
 * demanding change it can make. The type version it pins holds the approval
 * policy its instances follow.
 *
 * <p>Each {@code entity-create} node is checked and pinned the same way, against
 * its own type. A field that links another entity needs that Entity Type in the
 * project, and refuses a variable known to hold an entity of another type.
 */
@Service
public class EntityBindingService {
    /** Deployment-time problems with a process's entity binding. */
    public static final String BINDING_CODE = "ABADA-APL-ENTITY-002";
    /** A change process listed by the type is not deployed in the project. */
    public static final String CHANGE_PROCESS_CODE = "ABADA-APL-ENTITY-003";
    /** A linked form field that does not surely fill a required entity field, or is not copied (warning). */
    public static final String LINK_CODE = "ABADA-APL-ENTITY-004";

    /** A process in change mode the type does not allow: not listed, a field outside its list, too few approvals. */
    public static final String CHANGE_CODE = "ABADA-APL-ENTITY-005";

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SINGLE_VARIABLE = Pattern.compile("\\$\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*}");

    /**
     * What a deployment pins: the binding and the type version it seals against.
     * {@code reason} and {@code approvedBy} belong to {@code change} mode.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Binding(String typeKey, int typeVersion, String mode, String sealOn, Map<String, String> mapping,
            String reason, List<EntityBindingMeta.ApprovalStep> approvedBy) {
        @JsonIgnore
        public boolean changes() {
            return EntityBindingMeta.Mode.CHANGE.wireName().equals(mode);
        }
    }

    /** What one {@code entity-create} node fills, and the type version it seals against. */
    public record Creation(String typeKey, int typeVersion, Map<String, String> mapping) {}

    /** @param creates by node id */
    public record Resolution(Binding binding, Map<String, Creation> creates, List<BpmnValidationIssue> errors, List<BpmnValidationIssue> warnings) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /** One pinned Entity Type version. */
    public record PinnedType(String projectId, String typeKey, int version, EntityTypeDocument document,
            String schemaSha256) {}

    private final EntityTypeService types;
    private final PersistenceService persistence;
    private final JdbcTemplate jdbc;

    public EntityBindingService(EntityTypeService types, PersistenceService persistence, JdbcTemplate jdbc) {
        this.types = types;
        this.persistence = persistence;
        this.jdbc = jdbc;
    }

    /**
     * Checks the binding and the {@code entity-attach} and {@code entity-create}
     * nodes, and pins the type versions the process seals against. Reading pins nothing here:
     * every entity version names its own type version. Nothing happens for a
     * process that uses no entity.
     *
     * @param linked the fields of the process's task forms that are linked to an Entity Type
     */
    public Resolution resolve(String projectId, ParsedProcessDefinition definition, byte[] source, String deployedBy,
            List<FormSnapshotService.LinkedField> linked) {
        EntityBindingMeta meta = definition.getEntityBinding();
        if (meta == null && definition.getEntityAttaches().isEmpty() && definition.getEntityCreates().isEmpty()) {
            return new Resolution(null, Map.of(), List.of(), List.of());
        }
        Map<String, EntityTypeService.Loaded> available = types.types(projectId);
        List<BpmnValidationIssue> errors = new ArrayList<>();
        List<BpmnValidationIssue> warnings = new ArrayList<>();
        Map<String, String> pointers = nodePointers(source);
        for (EntityAttachMeta attach : definition.getEntityAttaches().values()) {
            if (!available.containsKey(attach.typeKey())) {
                errors.add(new BpmnValidationIssue(BINDING_CODE, ValidationSeverity.ERROR,
                        missingType(attach.typeKey()), null, attach.id(), AplParser.LANGUAGE_VERSION, null, null,
                        pointers.getOrDefault(attach.id(), "/flow/nodes") + "/entity_type"));
            }
        }
        Map<String, String> declared = declaredVariableTypes(source);
        Map<String, String> held = entityVariables(definition);
        Set<String> filled = new LinkedHashSet<>();
        if (meta != null && meta.mode() != EntityBindingMeta.Mode.READ) filled.add(meta.typeKey());
        definition.getEntityCreates().values().forEach(create -> filled.add(create.typeKey()));
        Map<String, Creation> creates = new LinkedHashMap<>();
        for (EntityCreateMeta create : definition.getEntityCreates().values()) {
            Creation creation = creation(projectId, create, available, linked, declared, held,
                    pointers.getOrDefault(create.id(), "/flow/nodes"), deployedBy, errors, warnings);
            if (creation != null) creates.put(create.id(), creation);
        }
        if (!filled.isEmpty()) warnUncopied(filled, linked, warnings);
        Binding binding = meta == null || meta.mode() == EntityBindingMeta.Mode.READ && available.containsKey(meta.typeKey())
                ? null : binding(projectId, definition, meta, available, linked, declared, held, deployedBy, errors,
                        warnings);
        return errors.isEmpty() ? new Resolution(binding, creates, List.of(), warnings)
                : new Resolution(null, Map.of(), errors, warnings);
    }

    /** The checked and pinned {@code metadata.entity}, or null once {@code errors} says why not. */
    private Binding binding(String projectId, ParsedProcessDefinition definition, EntityBindingMeta meta,
            Map<String, EntityTypeService.Loaded> available, List<FormSnapshotService.LinkedField> linked,
            Map<String, String> declared, Map<String, String> held, String deployedBy,
            List<BpmnValidationIssue> errors, List<BpmnValidationIssue> warnings) {
        EntityTypeService.Loaded loaded = available.get(meta.typeKey());
        if (loaded == null) {
            errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, "/metadata/entity/type",
                    missingType(meta.typeKey())));
            return null;
        }
        EntityTypeDocument type = loaded.document();
        boolean change = meta.mode() == EntityBindingMeta.Mode.CHANGE;
        EntityTypeDocument.ChangeProcess allowed = change ? type.changeProcess(definition.getId()) : null;
        if (change && allowed == null) {
            errors.add(issue(CHANGE_CODE, ValidationSeverity.ERROR, "/metadata/entity/type", "Entity Type '"
                    + type.key() + "' does not list '" + definition.getId() + "' under change.processes, so this"
                    + " process may not change its entities"));
            return null;
        }
        int before = errors.size();
        Target target = new Target("/metadata/entity/mapping", null, "this process", "metadata.entity.mapping");
        Map<String, String> mapping = withLinkedFields(target, meta.mapping(),
                meta.mode() == EntityBindingMeta.Mode.CREATE, type, linked, errors, warnings);
        if (mapping.isEmpty() && errors.size() == before) {
            errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, "/metadata/entity", "this process fills no field of"
                    + " Entity Type '" + type.key() + "': link a task form to it, or write metadata.entity.mapping"));
            return null;
        }
        if (change) {
            for (String field : mapping.keySet()) {
                if (type.field(field) != null && !allowed.fields().contains(field)) {
                    errors.add(issue(CHANGE_CODE, ValidationSeverity.ERROR, target.pointer() + "/" + field, "process '"
                            + definition.getId() + "' may not change '" + field + "': Entity Type '" + type.key()
                            + "' allows it " + allowed.fields()));
                }
            }
        }
        checkMapping(target, type, mapping, available, declared, held, errors);
        if (change) {
            approvals(meta, type, allowed, mapping, errors);
            if (!errors.isEmpty()) return null;
            PinnedType pinned = pin(projectId, loaded.resource().getContent(), type, deployedBy);
            return new Binding(type.key(), pinned.version(), meta.mode().wireName(), null, mapping, meta.reason(),
                    meta.approvedBy());
        }
        checkRequired(target, type, mapping, errors);
        if (type.businessKey().fromStartInput() != null && !declared.isEmpty()
                && !declared.containsKey(type.businessKey().fromStartInput())) {
            errors.add(issue(BINDING_CODE, ValidationSeverity.ERROR, "/metadata/entity/type", "Entity Type '"
                    + type.key() + "' takes its business key from start input '"
                    + type.businessKey().fromStartInput() + "', which this process does not declare"));
        }
        for (EntityTypeDocument.ChangeProcess listed : type.change().processes()) {
            if (persistence.findProcessDefinitionByProjectAndId(projectId, listed.key()) == null) {
                warnings.add(issue(CHANGE_PROCESS_CODE, ValidationSeverity.WARNING, "/metadata/entity/type",
                        "change process '" + listed.key() + "' listed by Entity Type '" + type.key()
                                + "' is not deployed in this project"));
            }
        }
        if (!errors.isEmpty()) return null;
        PinnedType pinned = pin(projectId, loaded.resource().getContent(), type, deployedBy);
        ensureSequence(projectId, type);
        return new Binding(type.key(), pinned.version(), meta.mode().wireName(), meta.sealOn().wireName(), mapping,
                null, null);
    }

    /** The checked and pinned mapping of an {@code entity-create} node, or null once {@code errors} says why not. */
    private Creation creation(String projectId, EntityCreateMeta node, Map<String, EntityTypeService.Loaded> available,
            List<FormSnapshotService.LinkedField> linked, Map<String, String> declared, Map<String, String> held,
            String pointer, String deployedBy, List<BpmnValidationIssue> errors, List<BpmnValidationIssue> warnings) {
        Target target = new Target(pointer + "/mapping", node.id(), "step '" + node.id() + "'", "its mapping");
        EntityTypeService.Loaded loaded = available.get(node.typeKey());
        if (loaded == null) {
            errors.add(target.issue(BINDING_CODE, pointer + "/entity_type", missingType(node.typeKey())));
            return null;
        }
        EntityTypeDocument type = loaded.document();
        int before = errors.size();
        Map<String, String> mapping = withLinkedFields(target, node.mapping(), true, type, linked, errors, warnings);
        checkMapping(target, type, mapping, available, declared, held, errors);
        checkRequired(target, type, mapping, errors);
        if (mapping.isEmpty() && errors.size() == before) {
            errors.add(target.issue(BINDING_CODE, target.pointer(), "this step fills no field of Entity Type '"
                    + type.key() + "': link a task form to it, or write its mapping"));
        }
        if (errors.size() > before) return null;
        PinnedType pinned = pin(projectId, loaded.resource().getContent(), type, deployedBy);
        ensureSequence(projectId, type);
        return new Creation(type.key(), pinned.version(), mapping);
    }

    /** What fills an entity: {@code metadata.entity} ({@code nodeId} null) or an {@code entity-create} node. */
    private record Target(String pointer, String nodeId, String subject, String where) {
        BpmnValidationIssue issue(String code, String path, String message) {
            return new BpmnValidationIssue(code, ValidationSeverity.ERROR, message, null, nodeId,
                    AplParser.LANGUAGE_VERSION, null, null, path);
        }
    }

    private static void checkMapping(Target target, EntityTypeDocument type, Map<String, String> mapping,
            Map<String, EntityTypeService.Loaded> available, Map<String, String> declared, Map<String, String> held,
            List<BpmnValidationIssue> errors) {
        for (Map.Entry<String, String> mapped : mapping.entrySet()) {
            String pointer = target.pointer() + "/" + mapped.getKey();
            EntityTypeDocument.Field field = type.field(mapped.getKey());
            if (field == null) {
                errors.add(target.issue(BINDING_CODE, pointer, "'" + mapped.getKey()
                        + "' is not a field of Entity Type '" + type.key() + "'"));
                continue;
            }
            for (String linkedType : field.linkedTypes()) {
                if (!available.containsKey(linkedType)) {
                    errors.add(target.issue(BINDING_CODE, pointer, "field '" + field.name() + "' links to "
                            + missingType(linkedType)));
                }
            }
            Matcher single = SINGLE_VARIABLE.matcher(mapped.getValue().strip());
            if (!single.matches()) continue;
            String variable = single.group(1);
            String variableType = declared.get(variable);
            if (variableType != null && !compatible(field.type(), variableType)) {
                errors.add(target.issue(BINDING_CODE, pointer, "field '" + field.name() + "' is a "
                        + field.type().wireName() + " but variable '" + variable + "' is declared as "
                        + variableType));
            } else if (held.containsKey(variable) && !held.get(variable).equals(field.entityType())) {
                errors.add(target.issue(BINDING_CODE, pointer, "variable '" + variable + "' holds an entity of type '"
                        + held.get(variable) + "', but field '" + field.name() + "' is "
                        + (field.entityType() == null ? "a " + field.type().wireName()
                                : "a link to '" + field.entityType() + "'")
                        + (field.type() == EntityTypeDocument.FieldType.LIST ? "; write ${[" + variable + "]}" : "")));
            }
        }
    }

    private static void checkRequired(Target target, EntityTypeDocument type, Map<String, String> mapping,
            List<BpmnValidationIssue> errors) {
        for (EntityTypeDocument.Field field : type.fields()) {
            if (field.required() && !mapping.containsKey(field.name())) {
                errors.add(target.issue(BINDING_CODE, target.pointer(), "required field '" + field.name()
                        + "' of Entity Type '" + type.key() + "' is not mapped and no linked form field fills it"));
            }
        }
    }

    /** The variables that hold an entity, with its type: a variable two steps fill with different types is left out. */
    private static Map<String, String> entityVariables(ParsedProcessDefinition definition) {
        Map<String, Set<String>> types = new LinkedHashMap<>();
        EntityBindingMeta meta = definition.getEntityBinding();
        if (meta != null && meta.resultVariable() != null) {
            types.computeIfAbsent(meta.resultVariable(), name -> new LinkedHashSet<>()).add(meta.typeKey());
        }
        definition.getEntityAttaches().values().forEach(node -> types.computeIfAbsent(node.resultVariable(),
                name -> new LinkedHashSet<>()).add(node.typeKey()));
        definition.getEntityCreates().values().forEach(node -> types.computeIfAbsent(node.resultVariable(),
                name -> new LinkedHashSet<>()).add(node.typeKey()));
        Map<String, String> held = new LinkedHashMap<>();
        types.forEach((variable, found) -> {
            if (found.size() == 1) held.put(variable, found.iterator().next());
        });
        return held;
    }

    /** Seals only update this row (which locks it), so concurrent seals never share a number. */
    private void ensureSequence(String projectId, EntityTypeDocument type) {
        if (type.businessKey().parts().stream().noneMatch(part -> part instanceof EntityTypeDocument.Sequence)) return;
        Integer present = jdbc.queryForObject("SELECT COUNT(*) FROM entity_key_sequences WHERE project_id = ?"
                + " AND type_key = ?", Integer.class, projectId, type.key());
        if (present == null || present == 0) {
            jdbc.update("INSERT INTO entity_key_sequences (project_id, type_key, last_value) VALUES (?, ?, 0)",
                    projectId, type.key());
        }
    }

    /** A change nobody could ever approve enough is refused at deployment, not at the end of the process. */
    private static void approvals(EntityBindingMeta meta, EntityTypeDocument type,
            EntityTypeDocument.ChangeProcess allowed, Map<String, String> mapping, List<BpmnValidationIssue> errors) {
        int needed = type.approvalsNeeded(allowed, mapping.keySet());
        if (meta.approvedBy().size() >= needed) return;
        List<String> sensitive = mapping.keySet().stream().map(type::field)
                .filter(field -> field != null && field.sensitive()).map(EntityTypeDocument.Field::name).toList();
        errors.add(issue(CHANGE_CODE, ValidationSeverity.ERROR, "/metadata/entity/approved_by", "a change by '"
                + allowed.key() + "' can need " + needed + " approvals"
                + (needed > allowed.approvals().min() ? " because it may change the sensitive " + sensitive : "")
                + ", but only " + meta.approvedBy().size() + " step(s) approve it"));
    }

    /**
     * The mapping to pin: what the process wrote, then {@code ${variable}} for
     * each linked form field it did not map. A mapping written by hand wins.
     */
    private static Map<String, String> withLinkedFields(Target target, Map<String, String> written, boolean creates,
            EntityTypeDocument type, List<FormSnapshotService.LinkedField> linked, List<BpmnValidationIssue> errors,
            List<BpmnValidationIssue> warnings) {
        Map<String, String> mapping = new LinkedHashMap<>(written);
        Map<String, List<FormSnapshotService.LinkedField>> byField = new LinkedHashMap<>();
        for (FormSnapshotService.LinkedField field : linked) {
            if (field.link().entityType().equals(type.key())) {
                byField.computeIfAbsent(field.link().entityField(), name -> new ArrayList<>()).add(field);
            }
        }
        for (EntityTypeDocument.Field field : type.fields()) {
            List<FormSnapshotService.LinkedField> sources = byField.get(field.name());
            if (sources == null) continue;
            Map<String, String> variables = new LinkedHashMap<>();
            sources.forEach(source -> variables.putIfAbsent(source.link().variable(), source.formKey()));
            if (!mapping.containsKey(field.name())) {
                if (variables.size() > 1) {
                    errors.add(target.issue(BINDING_CODE, target.pointer(), "field '"
                            + field.name() + "' is filled by several form fields: " + variables.entrySet().stream()
                                    .map(entry -> "'" + entry.getKey() + "' (form '" + entry.getValue() + "')")
                                    .collect(Collectors.joining(", "))
                            + "; use one variable name, or choose one in " + target.where()));
                    // Listed so it is not also reported as missing; the deployment is refused anyway.
                    mapping.put(field.name(), expression(sources.getFirst()));
                    continue;
                }
                mapping.put(field.name(), expression(sources.getFirst()));
            }
            String mapped = mapping.get(field.name()).strip();
            List<FormSnapshotService.LinkedField> read = sources.stream()
                    .filter(source -> expression(source).equals(mapped)).toList();
            // A field left blank in a change stays as it is.
            if (creates && field.required() && !read.isEmpty()
                    && read.stream().allMatch(source -> source.link().canBeBlank())) {
                FormSnapshotService.LinkedField first = read.getFirst();
                warnings.add(nodeIssue(ValidationSeverity.WARNING, LINK_CODE, first.nodeId(), "form '" + first.formKey()
                        + "': field '" + first.link().variable() + "' can be left blank or hidden, and required entity field '"
                        + field.name() + "' reads it when " + (target.nodeId() == null
                                ? "the process ends; unless another step sets it, the process cannot complete"
                                : target.subject() + " runs; unless another step sets it, that step stops")));
            }
        }
        return mapping;
    }

    private static void warnUncopied(Set<String> filled, List<FormSnapshotService.LinkedField> linked,
            List<BpmnValidationIssue> warnings) {
        Set<String> forms = new LinkedHashSet<>();
        for (FormSnapshotService.LinkedField field : linked) {
            if (filled.contains(field.link().entityType()) || !forms.add(field.formKey())) continue;
            warnings.add(nodeIssue(ValidationSeverity.WARNING, LINK_CODE, field.nodeId(), "form '" + field.formKey()
                    + "' is linked to Entity Type '" + field.link().entityType() + "', but this process only fills "
                    + filled.stream().map(type -> "'" + type + "'").collect(Collectors.joining(", "))
                    + ": its fields are not copied into an entity"));
        }
    }

    private static String expression(FormSnapshotService.LinkedField field) {
        return "${" + field.link().variable() + "}";
    }

    /**
     * The latest pinned version of the type when its document is unchanged,
     * otherwise a new immutable version. Callers hold the deployment's
     * transaction; two concurrent deployments of a changed type collide on the
     * primary key and one of them fails, as two deployments of one process do.
     */
    PinnedType pin(String projectId, byte[] content, EntityTypeDocument document, String deployedBy) {
        JsonNode tree;
        try {
            tree = YAML.readTree(content);
        } catch (IOException exception) {
            throw new IllegalStateException("Entity Type '" + document.key() + "' no longer parses", exception);
        }
        String schemaJson = CanonicalJson.write(tree);
        String sha = CanonicalJson.sha256(tree);
        List<Map<String, Object>> latest = jdbc.queryForList("SELECT version, schema_sha256 FROM entity_types"
                + " WHERE project_id = ? AND type_key = ? ORDER BY version DESC", projectId, document.key());
        if (!latest.isEmpty() && sha.equals(latest.getFirst().get("schema_sha256"))) {
            return new PinnedType(projectId, document.key(), ((Number) latest.getFirst().get("version")).intValue(),
                    document, sha);
        }
        int version = latest.isEmpty() ? 1 : ((Number) latest.getFirst().get("version")).intValue() + 1;
        jdbc.update("INSERT INTO entity_types (project_id, type_key, version, schema_json, schema_sha256,"
                + " deployed_by, deployed_at) VALUES (?, ?, ?, ?, ?, ?, ?)", projectId, document.key(), version,
                schemaJson, sha, deployedBy, Timestamp.from(Instant.now()));
        return new PinnedType(projectId, document.key(), version, document, sha);
    }

    /** A pinned type version, or null. */
    public PinnedType pinned(String projectId, String typeKey, int version) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT schema_json, schema_sha256 FROM entity_types"
                + " WHERE project_id = ? AND type_key = ? AND version = ?", projectId, typeKey, version);
        if (rows.isEmpty()) return null;
        try {
            JsonNode tree = JSON.readTree((String) rows.getFirst().get("schema_json"));
            return new PinnedType(projectId, typeKey, version, EntityTypeDocument.parse(tree),
                    (String) rows.getFirst().get("schema_sha256"));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Pinned Entity Type " + typeKey + " v" + version + " is unreadable",
                    exception);
        }
    }

    public String toJson(Binding binding) {
        if (binding == null) return null;
        try {
            return JSON.writeValueAsString(binding);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialise entity binding", exception);
        }
    }

    /** JSON for the definition column; null when no step creates an entity. */
    public String createsToJson(Map<String, Creation> creates) {
        if (creates.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(creates);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialise entity-create steps", exception);
        }
    }

    /** What this node of a deployment creates, or null. */
    public Creation creation(String json, String nodeId) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, new TypeReference<Map<String, Creation>>() {}).get(nodeId);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored entity-create steps are unreadable", exception);
        }
    }

    public Binding fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readValue(json, Binding.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored entity binding is unreadable", exception);
        }
    }

    static boolean compatible(EntityTypeDocument.FieldType field, String variableType) {
        if ("any".equals(variableType)) return true;
        return switch (field) {
            case STRING, ENUM, DATE, DATETIME -> "string".equals(variableType);
            case NUMBER -> "number".equals(variableType) || "integer".equals(variableType);
            case INTEGER -> "integer".equals(variableType);
            case BOOLEAN -> "boolean".equals(variableType);
            case OBJECT, FILE, ENTITY -> "object".equals(variableType);
            case LIST -> "list".equals(variableType);
        };
    }

    private static String missingType(String typeKey) {
        return "Entity Type '" + typeKey + "' does not exist in this project; add it under resources/ first";
    }

    private static Map<String, String> nodePointers(byte[] source) {
        Map<String, String> pointers = new LinkedHashMap<>();
        try {
            JsonNode nodes = YAML.readTree(source).path("flow").path("nodes");
            for (int index = 0; index < nodes.size(); index++) {
                pointers.putIfAbsent(nodes.get(index).path("id").asText(), "/flow/nodes/" + index);
            }
        } catch (IOException ignored) {
            // The parser has already accepted the source.
        }
        return pointers;
    }

    private static Map<String, String> declaredVariableTypes(byte[] source) {
        Map<String, String> declared = new LinkedHashMap<>();
        try {
            JsonNode variables = YAML.readTree(source).path("metadata").path("variables");
            for (JsonNode variable : variables) {
                String name = variable.path("name").asText(null);
                if (name != null) declared.put(name, variable.path("type").asText("any"));
            }
        } catch (IOException ignored) {
            // The parser has already accepted the source.
        }
        return declared;
    }

    private static BpmnValidationIssue nodeIssue(ValidationSeverity severity, String code, String nodeId,
            String message) {
        return new BpmnValidationIssue(code, severity, message, null, nodeId, AplParser.LANGUAGE_VERSION, null, null,
                null);
    }

    private static BpmnValidationIssue issue(String code, ValidationSeverity severity, String path, String message) {
        return new BpmnValidationIssue(code, severity, message, null, null, AplParser.LANGUAGE_VERSION, null, null,
                path);
    }
}
