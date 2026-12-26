package com.abada.engine.dto;

import com.abada.engine.bpmn.compatibility.BpmnValidationIssue;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A deployed definition. {@code validationIssues} is set only on a deployment
 * response: the non-blocking warnings recorded when the definition was compiled
 * (APL schema and variable findings). It is omitted when there are none.
 * {@code entityFields} are the Business Entity fields this version fills, by
 * its mapping or by linked task forms; omitted when it creates no entity.
 * {@code createdEntityFields} are the ones its {@code entity-create} steps
 * fill, by Entity Type; omitted when it has none.
 */
public record ProcessDefinitionDto(
        String projectId,
        String id,
        String name,
        String documentation,
        String bpmnXml,
        String deploymentId,
        int version,
        String schemaType,
        Instant createdAt,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<BpmnValidationIssue> validationIssues,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> entityFields,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Set<String>> createdEntityFields) {

    private static final ObjectMapper JSON = new ObjectMapper();

    public static ProcessDefinitionDto from(ProcessDefinitionEntity entity) {
        return new ProcessDefinitionDto(entity.getProjectId(), entity.getProcessKey(), entity.getName(), entity.getDocumentation(),
                entity.getBpmnXml(), entity.getDeploymentId(), entity.getVersion(), entity.getSchemaType(),
                entity.getCreatedAt(), List.of(), entityFields(entity.getEntityBinding()),
                createdEntityFields(entity.getEntityCreates()));
    }

    /** The deployment response: the definition plus the warnings recorded at compile time. */
    public static ProcessDefinitionDto deployed(ProcessDefinitionEntity entity) {
        ProcessDefinitionDto definition = from(entity);
        return new ProcessDefinitionDto(definition.projectId(), definition.id(), definition.name(),
                definition.documentation(), definition.bpmnXml(), definition.deploymentId(), definition.version(),
                definition.schemaType(), definition.createdAt(), recordedIssues(entity.getCompatibilityReport()),
                definition.entityFields(), definition.createdEntityFields());
    }

    private static List<String> entityFields(String binding) {
        if (binding == null || binding.isBlank()) return List.of();
        try {
            List<String> fields = new ArrayList<>();
            JSON.readTree(binding).path("mapping").fieldNames().forEachRemaining(fields::add);
            return List.copyOf(fields);
        } catch (Exception exception) {
            return List.of();
        }
    }

    private static Map<String, Set<String>> createdEntityFields(String creates) {
        if (creates == null || creates.isBlank()) return Map.of();
        try {
            Map<String, Set<String>> fields = new LinkedHashMap<>();
            JSON.readTree(creates).forEach(step -> step.path("mapping").fieldNames().forEachRemaining(
                    fields.computeIfAbsent(step.path("typeKey").asText(), type -> new LinkedHashSet<>())::add));
            return fields;
        } catch (Exception exception) {
            return Map.of();
        }
    }

    private static List<BpmnValidationIssue> recordedIssues(String report) {
        if (report == null || report.isBlank()) return List.of();
        try {
            JsonNode issues = JSON.readTree(report).path("issues");
            List<BpmnValidationIssue> result = new ArrayList<>();
            for (JsonNode issue : issues) result.add(JSON.treeToValue(issue, BpmnValidationIssue.class));
            return List.copyOf(result);
        } catch (Exception exception) {
            return List.of();
        }
    }
}
