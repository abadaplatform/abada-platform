package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.TaskManager;
import com.abada.engine.core.replay.ReplayRunner;
import com.abada.engine.parser.AplParser;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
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
 * Entities that link other entities, one or several and to any depth, and
 * entities sealed on the way by {@code entity-create}, on the importable demo
 * {@code examples/entity-links-demo}: a licence links a company, which links
 * its owners.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class)
@ActiveProfiles("test")
class EntityLinksTest {
    private static final Path DEMO = Path.of(System.getProperty("user.dir")).getParent()
            .resolve("examples/entity-links-demo");
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {};
    /** Creates a person from variables, then waits. */
    private static final String HIRE = fixture("apl/person-hire.apl.yaml");
    /** Links whatever the variable {@code owners} holds. */
    private static final String REGISTER = """
            version: abada.io/v1
            metadata:
              key: register
              name: Register
              entity:
                type: company
                mapping: { name: "${name}", legal_form: '${"partnership"}', owners: "${owners}" }
            flow:
              entry: start
              nodes:
                - { id: start, type: webhook, next: wait }
                - { id: wait, type: human-input, description: Wait, assignees: [abada-task-user], next: done }
                - { id: done, type: end }
            """;

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private TaskManager tasks;
    @Autowired private DatabaseTestHelper database;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityAttachService attachments;

    private String projectId;

    @BeforeEach
    void demo() throws Exception {
        database.cleanup();
        engine.clearMemory();
        projectId = project("links");
        for (String type : List.of("person", "company", "business_licence")) {
            store(projectId, "resources", type + ".entity.yaml", "ENTITY_TYPE", "application/yaml",
                    demo("resources/" + type + ".entity.yaml"));
        }
        for (String form : List.of("company", "owner", "ownership-transfer", "licence")) {
            store(projectId, "forms", form + ".json", "FORM", "application/json", demo("forms/" + form + ".json"));
        }
    }

    @Test
    void aProcessCreatesTheOwnersOnItsWayAndTheCompanyLinksThem() throws Exception {
        String instance = register("Kivu Coffee", "Amina Kabila", "Jean Ilunga");

        assertThat(engine.getProcessInstanceById(instance).isCompleted()).isTrue();
        Map<String, Object> company = data("CO-000001");
        assertThat(company).containsEntry("name", "Kivu Coffee");
        assertThat(links(company.get("owners"))).extracting(link -> link.get("key"))
                .containsExactly("PER-000001", "PER-000002");
        Map<String, Object> link = links(company.get("owners")).getFirst();
        assertThat(link).containsOnlyKeys("id", "type", "key", "version", "chain_sha256")
                .containsEntry("type", "person").containsEntry("version", 1)
                .containsEntry("chain_sha256", chain("PER-000001", 1));
        assertThat(data("PER-000002")).containsEntry("full_name", "Jean Ilunga");

        // An entity sealed on the way names its step, and claims no end of the instance.
        Map<String, Object> system = cast(content("PER-000001").get("system"));
        assertThat(system).containsEntry("activity_id", "create_owner").containsEntry("instance_id", instance)
                .doesNotContainKey("ended_at");
        assertThat(cast(content("CO-000001").get("system"))).containsKey("ended_at").doesNotContainKey("activity_id");
        for (String key : List.of("PER-000001", "PER-000002", "CO-000001")) {
            assertThat(get("/entities/" + id(key) + "/verify")).containsEntry("valid", true);
        }

        Map<String, Object> seen = get("/instances/" + instance + "/entity");
        assertThat(cast(seen.get("entity"))).containsEntry("businessKey", "CO-000001");
        assertThat(links(seen.get("created"))).extracting(entity -> entity.get("businessKey"))
                .containsExactly("PER-000001", "PER-000002");
        assertThat(links(seen.get("created")).getFirst()).containsEntry("activityId", "create_owner");
        assertThat(jdbc.queryForList("SELECT details_json FROM activity_history WHERE process_instance_id = ?"
                + " AND event_type = 'ENTITY_SEALED' ORDER BY occurred_at", String.class, instance)).hasSize(3)
                .allSatisfy(details -> assertThat(details).contains("chainSha256").doesNotContain("Amina"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE event_type = 'entity.created'"
                + " AND project_id = ?", Integer.class, projectId)).isEqualTo(3);
        // Personal data stays out of the variables the steps wrote.
        assertThat(engine.getProcessInstanceById(instance).getVariable("owners").toString())
                .contains("PER-000001").doesNotContain("Amina");
    }

    @Test
    void aChangeOfOwnerCreatesTheNewOneAndTheCompanyKeepsItsPast() throws Exception {
        register("Kivu Coffee", "Amina Kabila", "Jean Ilunga");
        deploy("ownership-transfer");
        String transfer = engine.startProcess(projectId, "ownership_transfer_demo", "alice", Map.of(), "CO-000001")
                .getId();
        complete(transfer, Map.of("leaving_owner", "PER-000001", "full_name", "Grace Mbuyi", "nationality", "CD",
                "reason", "Shares sold"));

        // The new owner is signed already; the approver sees exactly who arrives.
        Map<String, Object> change = cast(get("/instances/" + transfer + "/entity").get("change"));
        Map<String, Object> field = links(change.get("fields")).getFirst();
        assertThat(links(field.get("before"))).extracting(link -> link.get("key"))
                .containsExactly("PER-000001", "PER-000002");
        assertThat(links(field.get("after"))).extracting(link -> link.get("key"))
                .containsExactly("PER-000002", "PER-000003");
        engine.decideTask(open(transfer), "bob", List.of("abada-task-user"), "approve", null, Map.of());

        assertThat(links(data("CO-000001").get("owners"))).extracting(link -> link.get("key"))
                .containsExactly("PER-000002", "PER-000003");
        Map<String, Object> first = cast(cast(get("/entities/" + id("CO-000001") + "/versions/1").get("content"))
                .get("data"));
        assertThat(links(first.get("owners"))).extracting(link -> link.get("key"))
                .containsExactly("PER-000001", "PER-000002");
        assertThat(get("/entities/" + id("CO-000001") + "/verify")).containsEntry("valid", true)
                .containsEntry("headVersion", 2);
    }

    @Test
    void entitiesNestToAnyDepthAndEachLinkKeepsItsSignedVersion() throws Exception {
        register("Kivu Coffee", "Amina Kabila");
        String licence = licence();
        // The company moves on: a second owner signed version 2 of it.
        deploy("ownership-transfer");
        String transfer = engine.startProcess(projectId, "ownership_transfer_demo", "alice", Map.of(), "CO-000001")
                .getId();
        complete(transfer, Map.of("leaving_owner", "PER-000001", "full_name", "Grace Mbuyi", "nationality", "CD",
                "reason", "Shares sold"));
        engine.decideTask(open(transfer), "bob", List.of("abada-task-user"), "approve", null, Map.of());
        assertThat(cast(data("CO-000001"))).extracting("owners").asString().contains("PER-000002");

        // Licence, company, owner: each level names the version signed at the time.
        complete(licence, Map.of());
        Map<String, Object> company = cast(data("LIC-000001").get("company"));
        assertThat(company).containsEntry("key", "CO-000001").containsEntry("version", 1)
                .containsEntry("chain_sha256", chain("CO-000001", 1));
        Map<String, Object> linked = cast(cast(get("/entities/" + company.get("id") + "/versions/"
                + company.get("version")).get("content")).get("data"));
        Map<String, Object> owner = links(linked.get("owners")).getFirst();
        assertThat(owner).containsEntry("key", "PER-000001").containsEntry("version", 1);
        assertThat(cast(cast(get("/entities/" + owner.get("id") + "/versions/1").get("content")).get("data")))
                .containsEntry("full_name", "Amina Kabila");

        // A fourth level needs nothing more, and reading through the links gives the old owner, not the new one.
        deploySource("""
                version: abada.io/v1
                metadata: { key: inspect, name: Inspect }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: licence }
                    - { id: licence, type: entity-attach, entity_type: business_licence, key: "${'LIC-000001'}", result_variable: licence, next: company }
                    - { id: company, type: entity-attach, entity_type: company, key: "${licence.data.company}", result_variable: company, next: owner }
                    - { id: owner, type: entity-attach, entity_type: person, key: "${company.data.owners[0]}", result_variable: owner, next: today }
                    - { id: today, type: entity-attach, entity_type: company, key: "${licence.data.company.key}", result_variable: today, next: wait }
                    - { id: wait, type: human-input, description: Wait, assignees: [abada-task-user], next: done }
                    - { id: done, type: end }
                """);
        String inspect = engine.startProcess(projectId, "inspect", "alice", Map.of()).getId();
        assertThat(jdbc.queryForList("SELECT message FROM incidents", String.class)).isEmpty();
        assertThat(links(get("/instances/" + inspect + "/entity").get("attached")))
                .extracting(read -> read.get("businessKey") + " v" + read.get("version"))
                .containsExactly("LIC-000001 v1", "CO-000001 v1", "PER-000001 v1", "CO-000001 v2");
    }

    @Test
    void onlyARealEntityOfTheRightTypeAndProjectCanBeLinked() throws Exception {
        deploySource(HIRE);
        deploySource(REGISTER);
        Map<String, Object> amina = hire("Amina Kabila");
        Map<String, Object> other = new HashMap<>(amina);
        other.put("key", "PER-000009");
        Map<String, Object> later = new HashMap<>(amina);
        later.put("version", 2);

        refusedToSeal(List.of("PER-000001"), "owners[0]: is not an entity");
        refusedToSeal(amina, "owners: expected a list");
        refusedToSeal(List.of(other), "owners[0]: does not match the entity version it names");
        refusedToSeal(List.of(later), "names an entity version this project does not have");
        refusedToSeal(List.of(amina, amina), "owners[1]: links entity 'PER-000001' a second time");
        register("Kivu Coffee", "Jean Ilunga");
        refusedToSeal(List.of(Map.of("id", id("CO-000001"), "version", 1)), "must link an entity of type 'person'");

        String elsewhere = project("elsewhere");
        store(elsewhere, "resources", "person.entity.yaml", "ENTITY_TYPE", "application/yaml",
                demo("resources/person.entity.yaml"));
        engine.deploy(elsewhere, new ByteArrayInputStream(HIRE.getBytes(StandardCharsets.UTF_8)));
        Object foreign = engine.startProcess(elsewhere, "hire", "alice", Map.of("name", "Zoe", "country", "BE"))
                .getVariable("hired");
        refusedToSeal(List.of(foreign), "names an entity version this project does not have");

        String instance = engine.startProcess(projectId, "register", "alice",
                Map.of("name", "Good", "owners", List.of(amina))).getId();
        complete(instance, Map.of());
        // What the variable carried besides the link is not copied.
        assertThat(links(data("CO-000002").get("owners")).getFirst()).doesNotContainKey("data");
    }

    @Test
    void aRefusedCreationStopsTheStepWritesNothingAndCanBeRetried() throws Exception {
        deploySource(HIRE);
        String instance = engine.startProcess(projectId, "hire", "alice", Map.of("name", "X", "country", "Congo"))
                .getId();
        Map<String, Object> incident = jdbc.queryForMap("SELECT id, incident_type, message FROM incidents"
                + " WHERE process_instance_id = ? AND resolved_at IS NULL", instance);
        assertThat(incident).containsEntry("INCIDENT_TYPE", "ENTITY_NOT_CREATED");
        // The name is personal data: the incident says it is wrong, not why.
        assertThat(incident.get("MESSAGE")).asString().contains("full_name: does not match the Entity Type")
                .contains("nationality");
        assertThat(count("entities")).isZero();
        assertThat(jdbc.queryForObject("SELECT last_value FROM entity_key_sequences WHERE project_id = ?",
                Long.class, projectId)).isZero();
        assertThat(engine.getProcessInstanceById(instance).getVariables()).doesNotContainKeys("hired", "team");

        engine.updateProcessVariables(instance, Map.of("name", "Amina Kabila", "country", "CD", "team", "nobody"));
        engine.retryIncident(instance, (String) incident.get("ID"));
        assertThat(count("entities")).isZero();
        assertThat(jdbc.queryForObject("SELECT message FROM incidents WHERE process_instance_id = ?"
                + " AND resolved_at IS NULL", String.class, instance)).contains("'team'").contains("not a list");

        Map<String, Object> variables = new HashMap<>();
        variables.put("team", null);
        engine.updateProcessVariables(instance, variables);
        engine.retryIncident(instance, jdbc.queryForObject("SELECT id FROM incidents WHERE process_instance_id = ?"
                + " AND resolved_at IS NULL", String.class, instance));
        assertThat(id("PER-000001")).isNotNull();
        assertThat(links(engine.getProcessInstanceById(instance).getVariable("team"))).hasSize(1);

        // It stays when the instance is cancelled: it was signed.
        engine.cancelProcessInstance(instance, "not hired");
        assertThat(count("entities")).isEqualTo(1);
        assertThat(get("/instances/" + instance + "/entity")).containsEntry("state", "NONE");
    }

    @Test
    void aCommandThatFailsLaterTakesTheCreationBack() {
        // One command creates the owner, then completes the instance, which refuses the company.
        deploySource("""
                version: abada.io/v1
                metadata:
                  key: both
                  name: Both
                  entity: { type: company, mapping: { name: "${company}", legal_form: "${form}", owners: "${[owner]}" } }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: wait }
                    - { id: wait, type: human-input, description: Wait, assignees: [abada-task-user], next: owner }
                    - { id: owner, type: entity-create, entity_type: person, mapping: { full_name: "${name}", nationality: "${country}" }, result_variable: owner, next: done }
                    - { id: done, type: end }
                """);
        String instance = engine.startProcess(projectId, "both", "alice", Map.of("name", "Amina", "country", "CD",
                "company", "Kivu Coffee", "form", "guild")).getId();
        assertThatThrownBy(() -> complete(instance, Map.of())).hasMessageContaining("legal_form");
        assertThat(count("entities")).isZero();
        assertThat(count("entity_links")).isZero();

        complete(instance, Map.of("form", "partnership"));
        assertThat(links(data("CO-000001").get("owners"))).singleElement().satisfies(link ->
                assertThat(link).containsEntry("key", "PER-000001"));
    }

    @Test
    void aReplayHandsBackWhatTheOriginalCreatedAndSealsNothing() throws Exception {
        deploySource(HIRE);
        String original = engine.startProcess(projectId, "hire", "alice", Map.of("name", "Amina", "country", "CD"))
                .getId();
        assertThat(replayStop(attachments.replay(projectId, original))).isEqualTo("wait");
        String failed = engine.startProcess(projectId, "hire", "alice", Map.of("name", "A", "country", "CD")).getId();
        assertThat(replayStop(attachments.replay(projectId, failed))).isEqualTo("create");
        assertThat(count("entities")).isEqualTo(1);
    }

    @Test
    void theDeploymentRefusesALinkThatCannotHold() throws Exception {
        refused(REGISTER.replace("- { id: start, type: webhook, next: wait }", """
                - { id: start, type: webhook, next: load }
                    - { id: load, type: entity-attach, entity_type: company, key: CO-000001, result_variable: owners, next: wait }"""),
                "/metadata/entity/mapping/owners", "holds an entity of type 'company'");
        refused(HIRE.replace(", nationality: \"${country}\"", ""), "/flow/nodes/1/mapping",
                "required field 'nationality'");
        refused(HIRE.replace("nationality:", "country:"), "/flow/nodes/1/mapping/country", "is not a field");
        refused(HIRE.replace("entity_type: person", "entity_type: robot"), "/flow/nodes/1/entity_type", "'robot'");

        String empty = project("empty");
        store(empty, "resources", "company.entity.yaml", "ENTITY_TYPE", "application/yaml",
                demo("resources/company.entity.yaml"));
        assertThatThrownBy(() -> engine.deploy(empty, new ByteArrayInputStream(
                REGISTER.getBytes(StandardCharsets.UTF_8)))).isInstanceOf(BpmnValidationException.class)
                .hasMessageContaining("'owners' links to Entity Type 'person'");
    }

    private String register(String name, String... owners) throws Exception {
        deploy("company-registration");
        String instance = engine.startProcess(projectId, "company_registration_demo", "alice", Map.of()).getId();
        complete(instance, Map.of("company_name", name, "legal_form", "partnership"));
        for (int index = 0; index < owners.length; index++) {
            complete(instance, Map.of("full_name", owners[index], "nationality", "CD", "another_owner",
                    index < owners.length - 1));
        }
        return instance;
    }

    /** A licence for CO-000001, stopped before its end. */
    private String licence() throws Exception {
        deploy("business-licence");
        String instance = engine.startProcess(projectId, "business_licence_demo", "alice", Map.of()).getId();
        complete(instance, Map.of("company_ref", "CO-000001", "activity", "Coffee export"));
        assertThat(cast(engine.getProcessInstanceById(instance).getVariable("first_owner")))
                .containsEntry("key", "PER-000001");
        return instance;
    }

    private Map<String, Object> hire(String name) {
        return cast(engine.startProcess(projectId, "hire", "alice", Map.of("name", name, "country", "CD"))
                .getVariable("hired"));
    }

    private void refusedToSeal(Object owners, String message) {
        String instance = engine.startProcess(projectId, "register", "alice", Map.of("name", "Acme", "owners",
                owners)).getId();
        int before = count("entities");
        assertThatThrownBy(() -> complete(instance, Map.of())).hasMessageContaining(message);
        assertThat(count("entities")).isEqualTo(before);
        assertThat(get("/instances/" + instance + "/entity").toString()).contains("INVALID");
        engine.cancelProcessInstance(instance, "test");
    }

    private void refused(String source, String path, String message) {
        assertThatThrownBy(() -> deploySource(source)).isInstanceOfSatisfying(BpmnValidationException.class,
                error -> assertThat(error.getIssues()).anySatisfy(issue -> {
                    assertThat(issue.code()).isEqualTo(EntityBindingService.BINDING_CODE);
                    assertThat(issue.path()).isEqualTo(path);
                    assertThat(issue.message()).contains(message);
                }));
    }

    private String replayStop(com.abada.engine.core.EntityAttacher entities) {
        return new ReplayRunner().run(new AplParser().parse(HIRE.getBytes(StandardCharsets.UTF_8)),
                Map.of("name", "Amina", "country", "CD"), (activityId, work, inputs) -> {
                    throw new IllegalStateException("no agent here");
                }, activityId -> Optional.empty(), entities, Optional.empty()).stoppedAt();
    }

    private void complete(String instance, Map<String, Object> values) {
        engine.completeTask(open(instance), "alice", List.of("abada-task-user"), values);
    }

    private String open(String instance) {
        return tasks.getTasksForProcessInstance(instance).stream().filter(task -> !task.isCompleted())
                .findFirst().orElseThrow().getId();
    }

    private String id(String key) {
        return jdbc.queryForObject("SELECT id FROM entities WHERE project_id = ? AND business_key = ?", String.class,
                projectId, key);
    }

    private String chain(String key, int version) {
        return jdbc.queryForObject("SELECT chain_sha256 FROM entity_versions WHERE entity_id = ? AND version = ?",
                String.class, id(key), version);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE project_id = ?", Integer.class, projectId);
    }

    /** The content of the current version. */
    private Map<String, Object> content(String key) {
        String id = id(key);
        Integer head = jdbc.queryForObject("SELECT head_version FROM entities WHERE id = ?", Integer.class, id);
        return cast(get("/entities/" + id + "/versions/" + head).get("content"));
    }

    private Map<String, Object> data(String key) {
        return cast(content(key).get("data"));
    }

    private Map<String, Object> get(String path) {
        ResponseEntity<Map<String, Object>> response = rest.exchange("/v1/projects/" + projectId + path,
                HttpMethod.GET, new HttpEntity<>(headers()), MAP);
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private void deploy(String process) throws Exception {
        deploySource(demo("processes/" + process + ".apl.yaml"));
    }

    private void deploySource(String source) {
        engine.deploy(projectId, new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)));
    }

    private String project(String slug) {
        return (String) rest.exchange("/v1/projects", HttpMethod.POST, new HttpEntity<>(
                Map.of("slug", slug + "-" + System.nanoTime(), "name", slug, "description", ""), headers()), MAP)
                .getBody().get("id");
    }

    private void store(String project, String folder, String name, String kind, String contentType, String content) {
        String folderId = rest.exchange("/v1/projects/{p}/tree", HttpMethod.GET, new HttpEntity<>(headers()), LIST,
                project).getBody().stream()
                .filter(node -> "FOLDER".equals(node.get("kind")) && folder.equals(node.get("name")))
                .map(node -> (String) node.get("id")).findFirst().orElseThrow();
        ResponseEntity<Map<String, Object>> stored = rest.exchange("/v1/projects/{p}/resources", HttpMethod.POST,
                new HttpEntity<>(Map.of("name", name, "folderId", folderId, "kind", kind, "contentType", contentType,
                        "contentBase64", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8))),
                        headers()), MAP, project);
        assertThat(stored.getStatusCode()).as("%s", stored.getBody()).isEqualTo(HttpStatus.OK);
    }

    private static String fixture(String name) {
        try (var in = EntityLinksTest.class.getClassLoader().getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static String demo(String file) throws Exception {
        return Files.readString(DEMO.resolve(file));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> links(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private static HttpHeaders headers() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", "alice");
        headers.set("X-Groups", "abada-task-user");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }
}
