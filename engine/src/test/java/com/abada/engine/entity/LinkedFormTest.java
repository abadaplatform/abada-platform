package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.TaskManager;
import com.abada.engine.dto.ProcessDefinitionDto;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

/**
 * Forms linked to an Entity Type, end to end: the deployment copies the linked
 * fields into the entity, refuses contradictions and warns about values nothing
 * guarantees; the task refuses what the entity would refuse.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class LinkedFormTest {
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {};
    private static final String TYPE = """
            version: abada.io/v1
            kind: EntityType
            metadata: { key: customer_file, name: Customer file }
            business_key: { template: "CF-${country}-${seq:6}" }
            fields:
              - { name: full_name, type: string, required: true, min_length: 2 }
              - { name: country, type: string, required: true, pattern: "^[A-Z]{2}$" }
              - { name: nickname, type: string }
              - { name: risk, type: enum, enum: [low, high] }
            """;
    private static final String IDENTITY = """
            { "entityType": "customer_file", "fields": [
              { "id": "name", "type": "string", "label": "Name", "required": true, "entityField": "full_name" },
              { "id": "country", "type": "string", "label": "Country", "required": true, "entityField": "country" },
              { "id": "comment", "type": "textarea", "label": "Comment" }] }""";
    private static final String BINDING = "  entity: { type: customer_file }\n";

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private TaskManager tasks;
    @Autowired private DatabaseTestHelper database;

    private String projectId;

    @BeforeEach
    void project() {
        database.cleanup();
        engine.clearMemory();
        projectId = (String) rest.exchange("/v1/projects", HttpMethod.POST, new HttpEntity<>(
                Map.of("slug", "linked-" + System.nanoTime(), "name", "Linked", "description", ""), headers()), MAP)
                .getBody().get("id");
        store("resources", "customer_file.entity.yaml", "ENTITY_TYPE", "application/yaml", TYPE);
    }

    @Test
    void linkedFieldsReachTheEntityWithoutAMapping() {
        form("identity", IDENTITY);
        ProcessDefinitionEntity deployed = deploy(BINDING, "identity");
        assertThat(ProcessDefinitionDto.from(deployed).entityFields()).containsExactly("full_name", "country");
        String instanceId = start();

        ResponseEntity<Map<String, Object>> refused = complete(instanceId, Map.of("name", "Amina", "country", "Congo"));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(String.valueOf(refused.getBody())).contains("country").contains("pattern").doesNotContain("Congo");

        assertThat(complete(instanceId, Map.of("name", "Amina", "country", "CD", "comment", "ok")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        Map<String, Object> version = rest.exchange("/v1/projects/{p}/entities/{e}/versions/1", HttpMethod.GET,
                new HttpEntity<>(headers()), MAP, projectId, entities().getFirst().get("id")).getBody();
        assertThat(((Map<?, ?>) version.get("content")).get("data"))
                .isEqualTo(Map.of("full_name", "Amina", "country", "CD"));
        assertThat(entities().getFirst()).containsEntry("businessKey", "CF-CD-000001");
    }

    @Test
    void aMappingWrittenByHandWinsOverTheLink() {
        form("identity", IDENTITY);
        deploy("  entity: { type: customer_file, mapping: { full_name: '${name + \"!\"}', risk: '${\"low\"}' } }\n",
                "identity");
        String instanceId = start();
        complete(instanceId, Map.of("name", "Amina", "country", "CD"));
        Map<String, Object> version = rest.exchange("/v1/projects/{p}/entities/{e}/versions/1", HttpMethod.GET,
                new HttpEntity<>(headers()), MAP, projectId, entities().getFirst().get("id")).getBody();
        assertThat(((Map<?, ?>) version.get("content")).get("data"))
                .isEqualTo(Map.of("full_name", "Amina!", "country", "CD", "risk", "low"));
    }

    @Test
    void contradictionsStopTheDeploymentAndNameTheTask() {
        form("identity", IDENTITY.replace("\"required\": true, \"entityField\": \"full_name\"",
                "\"minLength\": 1, \"entityField\": \"full_name\""));
        assertThatThrownBy(() -> deploy(BINDING, "identity"))
                .isInstanceOfSatisfying(BpmnValidationException.class, error -> assertThat(error.getIssues())
                        .anySatisfy(issue -> {
                            assertThat(issue.code()).isEqualTo("ABADA-FORM-002");
                            assertThat(issue.elementId()).isEqualTo("task1");
                            assertThat(issue.message()).contains("identity").contains("minLength 1");
                        }));
    }

    @Test
    void aRequiredEntityFieldNothingFillsStopsTheDeployment() {
        form("identity", IDENTITY.replace(", \"entityField\": \"country\"", ""));
        assertThatThrownBy(() -> deploy(BINDING, "identity")).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("required field 'country'");
        form("plain", "{ \"fields\": [{ \"id\": \"a\", \"type\": \"string\", \"label\": \"A\" }] }");
        assertThatThrownBy(() -> deploy(BINDING, "plain")).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("fills no field");
    }

    @Test
    void aLinkedFieldThatCanBeLeftBlankIsAWarning() {
        form("identity", IDENTITY.replace("\"required\": true, \"entityField\": \"country\"",
                "\"entityField\": \"country\""));
        List<String> warnings = warnings(deploy(BINDING, "identity"), "ABADA-APL-ENTITY-004");
        assertThat(warnings).singleElement().satisfies(message ->
                assertThat(message).contains("country").contains("identity").contains("blank"));
        // A second form that always fills it settles the question.
        form("confirm", """
                { "entityType": "customer_file", "fields": [
                  { "id": "country", "type": "string", "label": "Country", "required": true, "entityField": "country" }] }""");
        assertThat(warnings(deploy(BINDING, "identity", "confirm"), "ABADA-APL-ENTITY-004")).isEmpty();
    }

    @Test
    void anOptionalFieldLeftBlankNeitherWarnsNorStopsTheEnd() {
        form("identity", IDENTITY.replace("{ \"id\": \"comment\"",
                "{ \"id\": \"nick\", \"type\": \"string\", \"label\": \"Nickname\", \"entityField\": \"nickname\" },"
                        + " { \"id\": \"comment\""));
        // risk: a variable no step sets, a key an object lacks, and a blank text the enum would refuse.
        for (String risk : List.of("${risk}", "${comment.level}", "${comment}")) {
            ProcessDefinitionEntity deployed = deploy("  entity: { type: customer_file, mapping: { risk: '" + risk
                    + "' } }\n", "identity");
            assertThat(warnings(deployed, "ABADA-APL-ENTITY-004")).isEmpty();
            Object comment = risk.contains(".") ? Map.of() : "";
            String instanceId = start();
            Map<String, Object> values = new HashMap<>(Map.of("name", "Amina", "country", "CD"));
            if (risk.contains(".")) engine.updateProcessVariables(instanceId, Map.of("comment", comment));
            else values.put("comment", comment);
            ResponseEntity<Map<String, Object>> ended = complete(instanceId, values);
            assertThat(ended.getStatusCode()).as("%s: %s", risk, ended.getBody()).isEqualTo(HttpStatus.OK);
            Map<String, Object> version = rest.exchange("/v1/projects/{p}/entities/{e}/versions/1", HttpMethod.GET,
                    new HttpEntity<>(headers()), MAP, projectId, entities().getFirst().get("id")).getBody();
            assertThat(((Map<?, ?>) version.get("content")).get("data"))
                    .as(risk).isEqualTo(Map.of("full_name", "Amina", "country", "CD"));
        }
        assertThat(entities()).hasSize(3);
    }

    @Test
    void anOptionalFieldWithAWrongValueOrABrokenExpressionStillStopsTheEnd() {
        form("identity", IDENTITY);
        for (String risk : List.of("${\"medium\"}", "${name - 1}")) {
            deploy("  entity: { type: customer_file, mapping: { risk: '" + risk + "' } }\n", "identity");
            assertThat(complete(start(), Map.of("name", "Amina", "country", "CD")).getStatusCode().isError())
                    .as(risk).isTrue();
        }
        assertThat(entities()).isEmpty();
    }

    @Test
    void aRequiredFieldNothingSetStillStopsTheEnd() {
        form("identity", IDENTITY.replace("\"required\": true, \"entityField\": \"country\"",
                "\"entityField\": \"country\""));
        deploy(BINDING, "identity");
        assertThat(complete(start(), Map.of("name", "Amina")).getStatusCode().isError()).isTrue();
        assertThat(entities()).isEmpty();
    }

    @Test
    void twoVariablesForOneEntityFieldNeedAMapping() {
        form("identity", IDENTITY);
        form("correct", """
                { "entityType": "customer_file", "fields": [
                  { "id": "checked_name", "type": "string", "label": "Name", "required": true, "entityField": "full_name" }] }""");
        assertThatThrownBy(() -> deploy(BINDING, "identity", "correct")).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("'name'").hasMessageContaining("'checked_name'").hasMessageContaining("mapping");
        deploy("  entity: { type: customer_file, mapping: { full_name: '${checked_name}' } }\n", "identity", "correct");
    }

    @Test
    void aFormLinkedToAnotherTypeIsNotCopied() {
        store("resources", "supplier.entity.yaml", "ENTITY_TYPE", "application/yaml",
                TYPE.replace("customer_file", "supplier"));
        form("identity", IDENTITY);
        form("supplier", """
                { "entityType": "supplier", "fields": [
                  { "id": "nick", "type": "string", "label": "Nickname", "required": true, "entityField": "nickname" }] }""");
        ProcessDefinitionEntity deployed = deploy(BINDING, "identity", "supplier");
        assertThat(warnings(deployed, "ABADA-APL-ENTITY-004")).singleElement().satisfies(message ->
                assertThat(message).contains("supplier").contains("not copied"));
        assertThat(ProcessDefinitionDto.from(deployed).entityFields()).containsExactly("full_name", "country");
    }

    @Test
    void aProcessWithoutAnEntityStillTakesTheRules() {
        form("identity", IDENTITY);
        deploy("", "identity");
        String instanceId = start();
        assertThat(complete(instanceId, Map.of("name", "Amina", "country", "Congo")).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        complete(instanceId, Map.of("name", "Amina", "country", "CD"));
        assertThat(entities()).isEmpty();
    }

    @Test
    void editingTheTypeDoesNotChangeOpenTasks() {
        form("identity", IDENTITY);
        deploy(BINDING, "identity");
        String instanceId = start();
        Map<String, Object> resource = resource("customer_file.entity.yaml");
        Map<String, Object> update = new HashMap<>();
        update.put("contentType", "application/yaml");
        update.put("contentBase64", base64(TYPE.replace("^[A-Z]{2}$", "^[A-Z]{3}$")));
        update.put("expectedRevision", resource.get("revision"));
        assertThat(rest.exchange("/v1/projects/{p}/resources/{r}", HttpMethod.PUT, new HttpEntity<>(update, headers()),
                MAP, projectId, resource.get("id")).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(complete(instanceId, Map.of("name", "Amina", "country", "CD")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private List<String> warnings(ProcessDefinitionEntity deployed, String code) {
        return ProcessDefinitionDto.deployed(deployed).validationIssues().stream()
                .filter(issue -> code.equals(issue.code())).map(issue -> issue.message()).toList();
    }

    private ProcessDefinitionEntity deploy(String metadata, String... formKeys) {
        StringBuilder source = new StringBuilder("version: abada.io/v1\nmetadata:\n  key: linked\n  name: Linked\n")
                .append(metadata).append("flow:\n  entry: start\n  nodes:\n    - { id: start, type: webhook, next: task1 }\n");
        for (int index = 1; index <= formKeys.length; index++) {
            source.append("    - { id: task").append(index).append(", type: human-input, assignees: [kyc], formKey: ")
                    .append(formKeys[index - 1]).append(", next: ")
                    .append(index == formKeys.length ? "done" : "task" + (index + 1)).append(" }\n");
        }
        source.append("    - { id: done, type: end }\n");
        return engine.deploy(projectId, new ByteArrayInputStream(source.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private String start() {
        return engine.startProcess(projectId, "linked", "alice", Map.of()).getId();
    }

    private ResponseEntity<Map<String, Object>> complete(String instanceId, Map<String, Object> values) {
        String taskId = tasks.getTasksForProcessInstance(instanceId).getFirst().getId();
        return rest.exchange("/v1/projects/{p}/tasks/{t}/complete", HttpMethod.POST,
                new HttpEntity<>(values, headers()), MAP, projectId, taskId);
    }

    private List<Map<String, Object>> entities() {
        return rest.exchange("/v1/projects/{p}/entities", HttpMethod.GET, new HttpEntity<>(headers()), LIST, projectId)
                .getBody();
    }

    private void form(String key, String json) {
        store("forms", key + ".json", "FORM", "application/json", json);
    }

    private void store(String folder, String name, String kind, String contentType, String content) {
        String folderId = tree().stream().filter(node -> folder.equals(node.get("name")))
                .map(node -> (String) node.get("id")).findFirst().orElseThrow();
        ResponseEntity<Map<String, Object>> stored = rest.exchange("/v1/projects/{p}/resources", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", name, "folderId", folderId, "kind", kind, "contentType", contentType,
                        "contentBase64", base64(content)), headers()), MAP, projectId);
        assertThat(stored.getStatusCode()).as("%s", stored.getBody()).isEqualTo(HttpStatus.OK);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resource(String name) {
        return tree().stream().filter(node -> "resources".equals(node.get("name")))
                .flatMap(node -> ((List<Map<String, Object>>) node.get("children")).stream())
                .filter(node -> name.equals(node.get("name"))).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> tree() {
        return rest.exchange("/v1/projects/{p}/tree", HttpMethod.GET, new HttpEntity<>(headers()), LIST, projectId)
                .getBody();
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", "alice");
        headers.set("X-Groups", "kyc,abada-task-user");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
