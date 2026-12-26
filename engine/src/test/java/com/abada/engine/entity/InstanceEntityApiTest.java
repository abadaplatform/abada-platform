package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.TaskManager;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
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
 * The entity seen from its instance, on the importable demo project
 * {@code examples/entity-demo}: a draft that fills in as the process runs and
 * leaves no trace in the database, then the sealed entity.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class InstanceEntityApiTest {
    private static final Path DEMO = Path.of(System.getProperty("user.dir")).getParent().resolve("examples/entity-demo");
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {};

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private TaskManager tasks;
    @Autowired private DatabaseTestHelper database;
    @Autowired private JdbcTemplate jdbc;

    private String projectId;

    @BeforeEach
    void importAndDeployTheDemo() throws Exception {
        database.cleanup();
        engine.clearMemory();
        projectId = (String) rest.exchange("/v1/projects", HttpMethod.POST, new HttpEntity<>(
                Map.of("slug", "entity-demo", "name", "Entity demo", "description", ""), headers("alice")), MAP)
                .getBody().get("id");
        HttpHeaders zip = headers("alice");
        zip.setContentType(MediaType.parseMediaType("application/zip"));
        ResponseEntity<Map<String, Object>> imported = rest.exchange("/v1/projects/{p}/import", HttpMethod.POST,
                new HttpEntity<>(demoZip(), zip), MAP, projectId);
        assertThat(imported.getStatusCode()).as("%s", imported.getBody()).isEqualTo(HttpStatus.OK);
        for (Map<String, Object> document : rest.exchange("/v1/projects/{p}/documents", HttpMethod.GET,
                new HttpEntity<>(headers("alice")), LIST, projectId).getBody()) {
            HttpHeaders deploy = headers("alice");
            deploy.setIfMatch("\"" + document.get("revision") + "\"");
            ResponseEntity<Map<String, Object>> deployed = rest.exchange("/v1/projects/{p}/documents/{d}/deploy",
                    HttpMethod.POST, new HttpEntity<>(deploy), MAP, projectId, document.get("id"));
            assertThat(deployed.getStatusCode()).as("%s", deployed.getBody()).isEqualTo(HttpStatus.OK);
        }
    }

    @Test
    void theDraftFillsInWhileTheProcessRunsThenBecomesTheSealedEntity() {
        String instanceId = start();

        Map<String, Object> empty = entity(instanceId, "alice");
        assertThat(empty).containsEntry("state", "DRAFT").containsEntry("typeKey", "customer_file")
                .containsEntry("businessKey", "CF-${country}-######").containsEntry("entity", null);
        assertThat(fields(empty)).hasSize(5).allSatisfy((name, field) ->
                assertThat(field).containsEntry("state", "WAITING").containsEntry("value", null)
                        .containsEntry("blocking", !name.equals("monthly_income")));

        complete(instanceId, Map.of("full_name", "Amina Kabila", "country", "CD", "monthly_income", 1500));
        Map<String, Object> partial = entity(instanceId, "alice");
        assertThat(partial).containsEntry("state", "DRAFT").containsEntry("businessKey", "CF-CD-######");
        assertThat(fields(partial).get("full_name")).containsEntry("state", "READY")
                .containsEntry("value", "Amina Kabila").containsEntry("expression", "${full_name}");
        assertThat(fields(partial).get("risk_level")).containsEntry("value", "medium");
        assertThat(fields(partial).get("decision")).containsEntry("state", "WAITING");

        // An optional field without a value never blocks the end; a required one does.
        Map<String, Object> cleared = new LinkedHashMap<>();
        cleared.put("monthly_income", null);
        cleared.put("review_outcome", null);
        engine.updateProcessVariables(instanceId, cleared);
        Map<String, Object> nulls = entity(instanceId, "alice");
        assertThat(fields(nulls).get("monthly_income")).containsEntry("state", "WAITING")
                .containsEntry("blocking", false);
        assertThat(fields(nulls).get("decision")).containsEntry("blocking", true);

        // Reading a draft writes nothing and takes no number.
        assertThat(count("entities")).isZero();
        assertThat(count("entity_versions")).isZero();
        assertThat(jdbc.queryForObject("SELECT last_value FROM entity_key_sequences WHERE project_id = ?",
                Long.class, projectId)).isZero();

        decide(instanceId);
        Map<String, Object> sealed = entity(instanceId, "alice");
        assertThat(sealed).containsEntry("state", "SEALED").containsEntry("businessKey", "CF-CD-000001");
        assertThat((List<?>) sealed.get("fields")).isEmpty();
        assertThat(sealed.get("entity")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("headVersion", 1).containsEntry("createdByInstanceId", instanceId);
    }

    @Test
    void theUpdateChangesTheFileOnceSomeoneElseApproves() {
        String producer = start();
        complete(producer, Map.of("full_name", "Amina Kabila", "country", "CD", "monthly_income", 1500));
        decide(producer);

        String update = engine.startProcess(projectId, "customer_update_demo", "alice", Map.of(), "CF-CD-000001")
                .getId();
        // Both prefilled fields are required, and one is left as it was.
        complete(update, Map.of("monthly_income", 4000, "reason", "New job"));
        Map<String, Object> change = asMap(entity(update, "alice").get("change"));
        assertThat(change).containsEntry("status", "OPEN").containsEntry("approvalsNeeded", 1);
        assertThat((List<?>) change.get("fields")).hasSize(2);
        String review = tasks.getTasksForProcessInstance(update).stream().filter(task -> !task.isCompleted())
                .findFirst().orElseThrow().getId();
        engine.decideTask(review, "bob", List.of("abada-task-user"), "approve", null, Map.of());
        assertThat(asMap(entity(update, "alice").get("change"))).containsEntry("status", "COMMITTED")
                .containsEntry("committedVersion", 2);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @Test
    void theComplaintReadsTheSealedFileAndShowsWhichVersion() {
        String producer = start();
        complete(producer, Map.of("full_name", "Amina Kabila", "country", "CD", "monthly_income", 500));
        decide(producer);

        String complaint = engine.startProcess(projectId, "customer_complaint_demo", "alice", Map.of()).getId();
        complete(complaint, Map.of("customer_ref", "CF-CD-000001", "complaint", "Card refused"));

        Map<String, Object> read = entity(complaint, "alice");
        assertThat(read).containsEntry("state", "NONE");
        assertThat((List<?>) read.get("attached")).singleElement().asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("businessKey", "CF-CD-000001").containsEntry("version", 1)
                .containsEntry("activityId", "load_file");
        // Rated high from the income: the file it read routed the complaint.
        assertThat(tasks.getTasksForProcessInstance(complaint)).filteredOn(task -> !task.isCompleted())
                .singleElement().satisfies(task -> assertThat(task.getTaskDefinitionKey()).isEqualTo("escalate"));
        assertThat(engine.getProcessInstanceById(complaint).getVariables().get("customer").toString())
                .contains("risk_level=high").doesNotContain("Amina");
    }

    @Test
    void aValueTheTypeRefusesIsShownBeforeItBlocksTheEnd() {
        String instanceId = start();
        engine.updateProcessVariables(instanceId, Map.of("country", "Congo", "full_name", 42));
        Map<String, Object> draft = entity(instanceId, "alice");
        assertThat(fields(draft).get("country")).containsEntry("state", "INVALID").containsEntry("value", "Congo");
        assertThat(fields(draft).get("country").get("problem")).asString().contains("does not match");
        assertThat(draft).containsEntry("businessKey", "CF-${country}-######");
    }

    @Test
    void personalDataIsHiddenFromAMemberWhoMayNotReadIt() {
        String instanceId = start();
        complete(instanceId, Map.of("full_name", "Amina Kabila", "country", "CD", "monthly_income", 1500));
        addViewer("carol");
        Map<String, Object> draft = entity(instanceId, "carol");
        assertThat(draft.toString()).doesNotContain("Amina");
        Map<String, Object> hidden = new LinkedHashMap<>();
        hidden.put("$pii", null);
        assertThat(fields(draft).get("full_name")).containsEntry("state", "READY").containsEntry("value", hidden);
        assertThat(fields(draft).get("country")).containsEntry("value", "CD");

        engine.updateProcessVariables(instanceId, Map.of("full_name", 4242));
        assertThat(entity(instanceId, "carol").toString()).contains("INVALID").doesNotContain("4242");
    }

    @Test
    void aStrangerAndAnotherProjectSeeNothing() {
        String instanceId = start();
        assertThat(read(projectId, instanceId, "mallory").getStatusCode().is4xxClientError()).isTrue();
        String other = (String) rest.exchange("/v1/projects", HttpMethod.POST, new HttpEntity<>(
                Map.of("slug", "other", "name", "Other", "description", ""), headers("alice")), MAP)
                .getBody().get("id");
        assertThat(read(other, instanceId, "alice").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aCancelledInstanceHasNoEntityAndAPlainProcessNeverHasOne() {
        String instanceId = start();
        engine.cancelProcessInstance(instanceId, "customer withdrew");
        assertThat(entity(instanceId, "alice")).containsEntry("state", "NOT_CREATED").containsEntry("entity", null);

        engine.deploy(projectId, new ByteArrayInputStream("""
                version: abada.io/v1
                metadata: { key: plain, name: Plain }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: wait }
                    - { id: wait, type: human-input, description: Wait, assignees: [abada-task-user], next: done }
                    - { id: done, type: end }
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String plain = engine.startProcess(projectId, "plain", "alice", Map.of()).getId();
        assertThat(entity(plain, "alice")).containsEntry("state", "NONE").containsEntry("typeKey", null);
    }

    private String start() {
        return engine.startProcess(projectId, "customer_file_demo", "alice", Map.of()).getId();
    }

    private void complete(String instanceId, Map<String, Object> values) {
        post(instanceId, "complete", values);
    }

    private void decide(String instanceId) {
        post(instanceId, "decision", Map.of("outcome", "approve"));
    }

    private void post(String instanceId, String action, Map<String, Object> body) {
        String taskId = tasks.getTasksForProcessInstance(instanceId).stream()
                .filter(task -> !task.isCompleted()).findFirst().orElseThrow().getId();
        ResponseEntity<Map<String, Object>> done = rest.exchange("/v1/projects/{p}/tasks/{t}/" + action,
                HttpMethod.POST, new HttpEntity<>(body, headers("alice")), MAP, projectId, taskId);
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.OK);
    }

    private void addViewer(String username) {
        read(projectId, "none", username);   // First sight registers the principal.
        String principal = jdbc.queryForObject("SELECT id FROM principals WHERE username = ?", String.class, username);
        ResponseEntity<Map<String, Object>> added = rest.exchange("/v1/projects/{p}/members/{m}", HttpMethod.PUT,
                new HttpEntity<>(Map.of("roles", List.of("VIEWER")), headers("alice")), MAP, projectId, principal);
        assertThat(added.getStatusCode().is2xxSuccessful()).as("%s", added.getBody()).isTrue();
    }

    private ResponseEntity<Map<String, Object>> read(String project, String instanceId, String user) {
        return rest.exchange("/v1/projects/{p}/instances/{i}/entity", HttpMethod.GET,
                new HttpEntity<>(headers(user)), MAP, project, instanceId);
    }

    private Map<String, Object> entity(String instanceId, String user) {
        ResponseEntity<Map<String, Object>> response = read(projectId, instanceId, user);
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> fields(Map<String, Object> entity) {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> field : (List<Map<String, Object>>) entity.get("fields")) {
            byName.put((String) field.get("name"), field);
        }
        return byName;
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE project_id = ?", Integer.class, projectId);
    }

    private static byte[] demoZip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes); var files = Files.walk(DEMO)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new ZipEntry(DEMO.relativize(file).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(file));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static HttpHeaders headers(String user) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", user);
        headers.set("X-Groups", "abada-task-user");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
