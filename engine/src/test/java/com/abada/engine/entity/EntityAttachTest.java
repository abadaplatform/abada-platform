package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.EntityAttacher;
import com.abada.engine.core.TaskManager;
import com.abada.engine.core.replay.ReplayRunner;
import com.abada.engine.parser.AplParser;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * B3: a complaint process loads the KYC file by key, mid-run or at start, and
 * the instance shows which version it read. The version stays pinned when the
 * entity moves on, personal data stays out of the variables, an entity that
 * cannot be read stops the step, and a replay reads the same version.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class EntityAttachTest {
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {};
    private static final String KEY = "KYC-CD-000001";

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private TaskManager tasks;
    @Autowired private EntityAttachService attachments;
    @Autowired private EntitySigningKeys keys;
    @Autowired private DatabaseTestHelper database;
    @Autowired private JdbcTemplate jdbc;

    private String projectId;

    @BeforeEach
    void projectWithASealedCustomer() throws Exception {
        database.cleanup();
        engine.clearMemory();
        projectId = project("kyc");
        addType(projectId);
        engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
        seal("CD", "medium");
    }

    @Test
    void aNodeReadsTheEntityByKeyAndTheInstanceShowsTheVersion() throws Exception {
        deploy("apl/kyc-complaint.apl.yaml");
        String instanceId = complaint(KEY);

        Map<?, ?> customer = (Map<?, ?>) engine.getProcessInstanceById(instanceId).getVariable("customer");
        assertThat(customer.get("type")).isEqualTo("customer_kyc");
        assertThat(customer.get("key")).isEqualTo(KEY);
        assertThat(customer.get("version")).isEqualTo(1);
        // Personal data (full_name, address) is not copied into the variables.
        assertThat(customer.get("data")).isEqualTo(Map.of("country", "CD", "risk_level", "medium",
                "status", "active"));
        assertThat(openTask(instanceId)).isEqualTo("handle");

        Map<String, Object> view = entityOf(instanceId);
        assertThat(view).containsEntry("state", "NONE");
        assertThat(attached(view)).singleElement().satisfies(read -> assertThat(read)
                .containsEntry("businessKey", KEY).containsEntry("typeKey", "customer_kyc")
                .containsEntry("version", 1).containsEntry("headVersion", 1)
                .containsEntry("activityId", "load_customer"));
        String history = jdbc.queryForObject("SELECT details_json FROM activity_history WHERE process_instance_id = ?"
                + " AND event_type = 'ENTITY_ATTACHED'", String.class, instanceId);
        assertThat(history).contains(KEY).doesNotContain("medium").doesNotContain("Amina");
    }

    @Test
    void aProcessInReadModeStartsOnAnEntity() throws Exception {
        deploy("apl/kyc-review-start.apl.yaml");
        ResponseEntity<Map<String, Object>> started = start("kyc_review", KEY, Map.of("reason", "yearly"));
        assertThat(started.getStatusCode()).as("%s", started.getBody()).isEqualTo(HttpStatus.OK);
        String instanceId = (String) started.getBody().get("processInstanceId");
        assertThat(((Map<?, ?>) engine.getProcessInstanceById(instanceId).getVariable("customer")).get("key"))
                .isEqualTo(KEY);
        assertThat(attached(entityOf(instanceId))).singleElement().satisfies(read -> assertThat(read)
                .containsEntry("activityId", null).containsEntry("version", 1));
        // The story of the instance opens with its start.
        assertThat(jdbc.queryForList("SELECT event_type FROM activity_history WHERE process_instance_id = ?"
                + " AND event_type IN ('PROCESS_STARTED', 'ENTITY_ATTACHED') ORDER BY occurred_at",
                String.class, instanceId)).containsExactly("PROCESS_STARTED", "ENTITY_ATTACHED");

        // The process seals nothing when it ends.
        completeOpenTask(instanceId, Map.of());
        assertThat(engine.getProcessInstanceById(instanceId).isCompleted()).isTrue();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM entities WHERE project_id = ?", Integer.class,
                projectId)).isEqualTo(1);
        assertThat(entityOf(instanceId)).containsEntry("state", "NONE");
    }

    @Test
    void aStartWithoutTheRightEntityStartsNothing() throws Exception {
        deploy("apl/kyc-review-start.apl.yaml");
        deploy("apl/kyc-complaint.apl.yaml");
        int before = instances();
        assertThat(start("kyc_review", null, Map.of()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<Map<String, Object>> unknown = start("kyc_review", "KYC-CD-000099", Map.of());
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(unknown.getBody().toString()).contains("KYC-CD-000099");
        assertThat(start("kyc_complaint", KEY, Map.of("customer_ref", KEY)).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(instances()).isEqualTo(before);
    }

    @Test
    void anUnknownKeyStopsTheStepUntilTheVariableIsCorrectedAndRetried() throws Exception {
        deploy("apl/kyc-complaint.apl.yaml");
        String instanceId = complaint("KYC-CD-000099");
        Map<String, Object> incident = jdbc.queryForMap("SELECT id, incident_type, message FROM incidents"
                + " WHERE process_instance_id = ? AND resolved_at IS NULL", instanceId);
        assertThat(incident.get("INCIDENT_TYPE")).isEqualTo("ENTITY_NOT_ATTACHED");
        assertThat(incident.get("MESSAGE")).asString().contains("KYC-CD-000099");
        assertThat(attached(entityOf(instanceId))).isEmpty();

        engine.updateProcessVariables(instanceId, Map.of("customer_ref", KEY));
        engine.retryIncident(instanceId, (String) incident.get("ID"));
        assertThat(openTask(instanceId)).isEqualTo("handle");
        assertThat(attached(entityOf(instanceId))).hasSize(1);
    }

    @Test
    void anotherProjectsEntityAndAnEditedEntityAreRefused() throws Exception {
        String other = project("other");
        addType(other);
        engine.deploy(other, new ByteArrayInputStream(resource("apl/kyc-complaint.apl.yaml")));
        String foreign = engine.startProcess(other, "kyc_complaint", "alice", Map.of("customer_ref", KEY)).getId();
        assertThat(incidentMessage(foreign)).contains("no entity of type");

        deploy("apl/kyc-complaint.apl.yaml");
        jdbc.update("UPDATE entity_versions SET content_json = REPLACE(content_json, '\"medium\"', '\"low\"')"
                + " WHERE project_id = ?", projectId);
        assertThat(incidentMessage(complaint(KEY))).contains("integrity check").doesNotContain("low");
    }

    @Test
    void theVersionStaysPinnedWhenTheEntityMovesOnAndAReplayReadsItAgain() throws Exception {
        deploy("apl/kyc-complaint.apl.yaml");
        String first = complaint(KEY);
        appendVersion2WithHighRisk();
        String second = complaint(KEY);

        assertThat(attached(entityOf(first))).singleElement().satisfies(read ->
                assertThat(read).containsEntry("version", 1).containsEntry("headVersion", 2));
        assertThat(attached(entityOf(second))).singleElement().satisfies(read ->
                assertThat(read).containsEntry("version", 2));
        assertThat(openTask(first)).isEqualTo("handle");
        assertThat(openTask(second)).isEqualTo("escalate");

        // Replayed today, the first case still reads version 1 and takes the same branch.
        assertThat(replayStop(attachments.replay(projectId, first), KEY)).isEqualTo("handle");
        assertThat(replayStop(attachments.replay(projectId, second), KEY)).isEqualTo("escalate");
        // A key the original never read is not guessed.
        seal("BE", "low");
        assertThat(replayStop(attachments.replay(projectId, first), "KYC-BE-000002")).isEqualTo("load_customer");
    }

    @Test
    void theDeploymentNamesAMissingTypeAndRefusesACallToAProcessThatStartsOnAnEntity() throws Exception {
        String empty = project("empty");
        assertThatThrownBy(() -> engine.deploy(empty,
                new ByteArrayInputStream(resource("apl/kyc-complaint.apl.yaml"))))
                .isInstanceOfSatisfying(BpmnValidationException.class, error -> assertThat(error.getIssues())
                        .anySatisfy(issue -> {
                            assertThat(issue.code()).isEqualTo(EntityBindingService.BINDING_CODE);
                            assertThat(issue.path()).isEqualTo("/flow/nodes/1/entity_type");
                        }));
        assertThatThrownBy(() -> engine.deploy(empty,
                new ByteArrayInputStream(resource("apl/kyc-review-start.apl.yaml"))))
                .isInstanceOf(BpmnValidationException.class).hasMessageContaining("customer_kyc");

        deploy("apl/kyc-review-start.apl.yaml");
        assertThatThrownBy(() -> engine.deploy(projectId, new ByteArrayInputStream("""
                version: abada.io/v1
                metadata: { key: caller, name: Caller }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: call }
                    - { id: call, type: call-process, process: kyc_review, outputs: { verdict: verdict }, next: done }
                    - { id: done, type: end }
                """.getBytes(StandardCharsets.UTF_8)))).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("starts on an entity");
    }

    /** Where a replay of the complaint process stops: no reviewer decision is scripted. */
    private String replayStop(EntityAttacher entities, String key) throws Exception {
        return new ReplayRunner().run(new AplParser().parse(resource("apl/kyc-complaint.apl.yaml")),
                Map.of("customer_ref", key), (activityId, work, inputs) -> {
                    throw new IllegalStateException("no agent here");
                }, activityId -> Optional.empty(), entities, Optional.empty()).stoppedAt();
    }

    /** What a change request will commit (B4): version 2, chained and signed like version 1. */
    private void appendVersion2WithHighRisk() throws Exception {
        Map<String, Object> v1 = jdbc.queryForMap("SELECT * FROM entity_versions WHERE version = 1"
                + " AND project_id = ?", projectId);
        String entityId = (String) v1.get("ENTITY_ID");
        String stored = jdbc.queryForObject("SELECT content_json FROM entity_versions WHERE version = 1"
                + " AND project_id = ?", String.class, projectId);
        var content = (com.fasterxml.jackson.databind.node.ObjectNode)
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(stored);
        ((com.fasterxml.jackson.databind.node.ObjectNode) content.path("entity")).put("version", 2);
        ((com.fasterxml.jackson.databind.node.ObjectNode) content.path("data")).put("risk_level", "high");
        String contentSha = CanonicalJson.sha256(content);
        String previous = (String) v1.get("CHAIN_SHA256");
        String chain = EntityChain.chainSha256(entityId, 2, contentSha, previous);
        var signed = keys.sign(EntityChain.signedBytes(chain));
        jdbc.update("INSERT INTO entity_versions (entity_id, version, project_id, type_key, type_version, content_json,"
                + " content_format, content_sha256, prev_chain_sha256, chain_sha256, signature, key_id, committed_by,"
                + " committed_at, valid_from) SELECT entity_id, 2, project_id, type_key, type_version, ?,"
                + " content_format, ?, ?, ?, ?, ?, committed_by, committed_at, valid_from FROM entity_versions"
                + " WHERE version = 1 AND entity_id = ?", CanonicalJson.write(content), contentSha, previous, chain,
                signed.signature(), signed.keyId(), entityId);
        jdbc.update("UPDATE entities SET head_version = 2 WHERE id = ?", entityId);
    }

    private void seal(String country, String risk) {
        String instanceId = engine.startProcess(projectId, "kyc_onboarding", "alice", Map.of("applicant",
                Map.of("name", "Amina Kabila", "country", country, "address",
                        Map.of("street", "12 avenue du Fleuve", "city", "Kinshasa")))).getId();
        completeOpenTask(instanceId, Map.of("risk_level", risk));
    }

    private String complaint(String key) {
        return engine.startProcess(projectId, "kyc_complaint", "alice", Map.of("customer_ref", key)).getId();
    }

    private void completeOpenTask(String instanceId, Map<String, Object> values) {
        String task = tasks.getTasksForProcessInstance(instanceId).stream().filter(open -> !open.isCompleted())
                .findFirst().orElseThrow().getId();
        engine.completeTask(task, "alice", List.of("kyc"), values);
    }

    private String openTask(String instanceId) {
        return tasks.getTasksForProcessInstance(instanceId).stream().filter(task -> !task.isCompleted())
                .findFirst().orElseThrow().getTaskDefinitionKey();
    }

    private String incidentMessage(String instanceId) {
        return jdbc.queryForObject("SELECT message FROM incidents WHERE process_instance_id = ?", String.class,
                instanceId);
    }

    private int instances() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM process_instances", Integer.class);
    }

    private ResponseEntity<Map<String, Object>> start(String process, String entityKey, Map<String, Object> body) {
        return rest.exchange("/v1/projects/{p}/processes/{k}/start"
                        + (entityKey == null ? "" : "?entityKey=" + entityKey), HttpMethod.POST,
                new HttpEntity<>(body, headers()), MAP, projectId, process);
    }

    private Map<String, Object> entityOf(String instanceId) {
        ResponseEntity<Map<String, Object>> response = rest.exchange("/v1/projects/{p}/instances/{i}/entity",
                HttpMethod.GET, new HttpEntity<>(headers()), MAP, projectId, instanceId);
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> attached(Map<String, Object> view) {
        return (List<Map<String, Object>>) view.get("attached");
    }

    private void deploy(String fixture) throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(resource(fixture)));
    }

    private String project(String slug) {
        return (String) rest.exchange("/v1/projects", HttpMethod.POST, new HttpEntity<>(
                Map.of("slug", slug + "-" + System.nanoTime(), "name", slug, "description", ""), headers()), MAP)
                .getBody().get("id");
    }

    private void addType(String project) throws Exception {
        String resources = rest.exchange("/v1/projects/{p}/tree", HttpMethod.GET, new HttpEntity<>(headers()), LIST,
                project).getBody().stream()
                .filter(node -> "FOLDER".equals(node.get("kind")) && "resources".equals(node.get("name")))
                .map(node -> (String) node.get("id")).findFirst().orElseThrow();
        assertThat(rest.exchange("/v1/projects/{p}/resources", HttpMethod.POST, new HttpEntity<>(Map.of(
                "name", "customer_kyc.entity.yaml", "folderId", resources, "kind", "ENTITY_TYPE", "contentType",
                "application/yaml", "contentBase64", Base64.getEncoder().encodeToString(
                        resource("entity/customer_kyc.entity.yaml"))), headers()), MAP, project).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", "alice");
        headers.set("X-Groups", "kyc");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static byte[] resource(String name) throws Exception {
        try (InputStream in = EntityAttachTest.class.getClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }
}
