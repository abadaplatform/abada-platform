package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.ExternalTaskCommandService;
import com.abada.engine.core.TaskManager;
import com.abada.engine.core.exception.ProcessEngineException;
import com.abada.engine.core.replay.ReplayRunner;
import com.abada.engine.dto.FetchAndLockRequest;
import com.abada.engine.parser.AplParser;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
 * B4: a sealed entity changes only through a change process its type lists.
 * The change is approved by people who did not ask for it, on exactly the
 * values they saw, and becomes the next signed version.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class,
        properties = {"abada.insight.llm.base-url=http://llm.test.invalid/v1", "abada.insight.llm.api-key=test-key"})
@ActiveProfiles("test")
class EntityChangeTest {
    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {};
    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST =
            new ParameterizedTypeReference<>() {};
    private static final String KEY = "KYC-CD-000001";
    private static final Map<String, Object> RAISE = Map.of("proposed_risk", "high", "reason", "New sanctions list");

    @Autowired private TestRestTemplate rest;
    @Autowired private AbadaEngine engine;
    @Autowired private TaskManager tasks;
    @Autowired private EntityAttachService attachments;
    @Autowired private DatabaseTestHelper database;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ExternalTaskCommandService workers;

    private String projectId;
    private String entityId;

    @BeforeEach
    void projectWithASealedCustomer() throws Exception {
        database.cleanup();
        engine.clearMemory();
        projectId = project();
        store("resources", "customer_kyc.entity.yaml", "ENTITY_TYPE", "application/yaml",
                text("entity/customer_kyc.entity.yaml"));
        deploy("apl/kyc-onboarding.apl.yaml");
        String created = engine.startProcess(projectId, "kyc_onboarding", "alice", Map.of("applicant",
                Map.of("name", "Amina Kabila", "country", "CD", "address",
                        Map.of("street", "12 avenue du Fleuve", "city", "Kinshasa")))).getId();
        complete(created, "alice", Map.of("risk_level", "medium"));
        entityId = jdbc.queryForObject("SELECT id FROM entities WHERE project_id = ?", String.class, projectId);
    }

    @Test
    void twoOtherPeopleApproveAndTheNextVersionIsSigned() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", Map.of());
        assertThat(summary().get("openChangeRequestId")).isNotNull();
        complete(instance, "alice", RAISE);

        assertThatThrownBy(() -> decide(instance, "alice", "approve")).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("asked for this change");
        decide(instance, "bob", "approve");
        assertThatThrownBy(() -> decide(instance, "bob", "approve")).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("already approved");
        assertThat(summary()).containsEntry("headVersion", 1);
        decide(instance, "carol", "approve");

        assertThat(engine.getProcessInstanceById(instance).isCompleted()).isTrue();
        assertThat(summary()).containsEntry("headVersion", 2).containsEntry("openChangeRequestId", null);
        Map<String, Object> v2 = get("/entities/" + entityId + "/versions/2");
        assertThat(v2).containsEntry("reason", "New sanctions list").containsEntry("committedBy", "alice");
        Map<?, ?> content = (Map<?, ?>) v2.get("content");
        assertThat((Map<String, Object>) cast(content.get("data"))).containsEntry("risk_level", "high")
                .containsEntry("country", "CD").containsEntry("full_name", "Amina Kabila");
        Map<String, Object> change = cast(content.get("change"));
        assertThat(change).containsEntry("requested_by", "alice").containsEntry("base_version", 1)
                .containsEntry("fields", List.of("risk_level"));
        assertThat(change.get("approved_by").toString()).contains("bob", "carol");
        // An unchanged field still says where it came from; the changed one names the change process instance.
        Map<String, Object> provenance = cast(content.get("provenance"));
        assertThat(provenance.get("country").toString()).doesNotContain(instance);
        assertThat(provenance.get("risk_level").toString()).contains(instance);
        assertThat(get("/entities/" + entityId + "/verify")).containsEntry("valid", true)
                .containsEntry("headVersion", 2);
        assertThat(jdbc.queryForList("SELECT role FROM entity_links WHERE instance_id = ? ORDER BY id", String.class,
                instance)).containsExactly("READ_BY", "CHANGED_BY");
        String event = jdbc.queryForObject("SELECT payload_json FROM outbox_events WHERE event_type ="
                + " 'entity.version.committed'", String.class);
        assertThat(event).contains(KEY).contains("risk_level").doesNotContain("high").doesNotContain("sanctions");

        Map<String, Object> diff = get("/entities/" + entityId + "/diff?from=1&to=2");
        assertThat((List<Map<String, Object>>) cast(diff.get("changes"))).singleElement().satisfies(field ->
                assertThat(field).containsEntry("name", "risk_level").containsEntry("before", "medium")
                        .containsEntry("after", "high"));
    }

    @Test
    void onlySomeoneWhoMayApproveCanTakeAnApprovingTask() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", Map.of());
        // A step that approves nothing stays open to the person who asked.
        engine.claim(open(instance), "alice", List.of("kyc"));
        engine.unclaim(open(instance), "alice");
        complete(instance, "bob", RAISE);

        String first = open(instance);
        assertThatThrownBy(() -> engine.claim(first, "alice", List.of("kyc")))
                .isInstanceOf(ProcessEngineException.class).hasMessageContaining("asked for this change");
        assertThatThrownBy(() -> engine.claim(first, "bob", List.of("kyc")))
                .isInstanceOf(ProcessEngineException.class).hasMessageContaining("proposed values");
        // Deciding without a claim takes the task too, whatever the outcome.
        assertThatThrownBy(() -> decide(instance, "alice", "reject")).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("asked for this change");
        ResponseEntity<Map<String, Object>> refused = rest.exchange("/v1/projects/{p}/tasks/{t}/claim",
                HttpMethod.POST, new HttpEntity<>(headers("alice")), MAP, projectId, first);
        assertThat(refused.getStatusCode().is4xxClientError()).isTrue();
        assertThat(refused.getBody().toString()).contains("asked for this change");

        // The refusals left the task free.
        engine.claim(first, "carol", List.of("kyc"));
        decide(instance, "carol", "approve");
        String second = open(instance);
        assertThatThrownBy(() -> engine.claim(second, "carol", List.of("kyc")))
                .isInstanceOf(ProcessEngineException.class).hasMessageContaining("already approved");
        engine.claim(second, "dave", List.of("kyc"));
    }

    @Test
    void aChangeThatIsNotReadyCanStillBeTakenAndSentBack() throws Exception {
        deploy("apl/kyc-address-change.apl.yaml");
        String instance = change("kyc_address_change", "alice", Map.of("new_country", "BE"));
        complete(instance, "alice", Map.of());
        engine.claim(open(instance), "bob", List.of("kyc"));
        decide(instance, "bob", "correct");
    }

    @Test
    void aRejectionLeavesTheEntityAsItWasAndFreesIt() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", RAISE);
        complete(instance, "alice", Map.of());
        decide(instance, "bob", "approve");
        decide(instance, "carol", "reject");
        assertThat(summary()).containsEntry("headVersion", 1).containsEntry("openChangeRequestId", null);
        assertThat(requests()).singleElement().satisfies(request -> assertThat(request)
                .containsEntry("status", "REJECTED").containsEntry("requestedBy", "alice"));
    }

    @Test
    void oneChangeAtATimeAndAnEndedInstanceFreesTheEntity() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        deploy("apl/kyc-address-change.apl.yaml");
        String first = change("kyc_risk_review", "alice", RAISE);
        ResponseEntity<Map<String, Object>> second = start("kyc_address_change", Map.of());
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(second.getBody().toString()).contains("kyc_risk_review").contains(first);

        engine.cancelProcessInstance(first, "mistake");
        String third = change("kyc_address_change", "alice", Map.of());
        engine.failProcess(third);
        assertThat(summary()).containsEntry("headVersion", 1).containsEntry("openChangeRequestId", null);
        assertThat(requests()).extracting(request -> request.get("status")).containsExactly("ABANDONED", "ABANDONED");
    }

    @Test
    void aValueEditedAfterAnApprovalNeedsNewApprovals() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", RAISE);
        complete(instance, "alice", Map.of());
        decide(instance, "bob", "approve");
        engine.updateProcessVariables(instance, Map.of("proposed_risk", "low"));
        decide(instance, "carol", "approve");
        // One approval of "low" where two are needed: nothing is written.
        assertThat(summary()).containsEntry("headVersion", 1).containsEntry("openChangeRequestId", null);
        assertThat(requests()).singleElement().satisfies(request -> {
            assertThat(request).containsEntry("status", "ABANDONED");
            assertThat(request.get("detail")).asString().contains("1 of 2");
        });
    }

    @Test
    void aReviewerCannotApproveValuesThatChangedAfterTheyReadThem() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", RAISE);
        complete(instance, "alice", Map.of());
        String task = open(instance);
        String seen = (String) ((Map<?, ?>) get("/tasks/" + task + "/entity-change").get("change")).get("digest");
        engine.updateProcessVariables(instance, Map.of("proposed_risk", "low"));
        ResponseEntity<Map<String, Object>> late = approve(task, "bob", seen);
        assertThat(late.getStatusCode().is4xxClientError()).isTrue();
        assertThat(late.getBody().toString()).contains("changed since you opened");
        String current = (String) ((Map<?, ?>) get("/tasks/" + task + "/entity-change").get("change")).get("digest");
        assertThat(approve(task, "bob", current).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map<String, Object>> approve(String task, String user, String digest) {
        viewer(user);
        return rest.exchange("/v1/projects/{p}/tasks/{t}/decision", HttpMethod.POST, new HttpEntity<>(
                Map.of("outcome", "approve", "entityChange", digest), headers(user)), MAP, projectId, task);
    }

    @Test
    void whoeverEditedTheValuesCannotApproveThem() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", Map.of());
        complete(instance, "bob", RAISE);
        assertThatThrownBy(() -> decide(instance, "bob", "approve")).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("proposed");
        // Changing the value while approving it is the same thing.
        String task = open(instance);
        assertThatThrownBy(() -> engine.decideTask(task, "carol", List.of("kyc"), "approve", null,
                Map.of("proposed_risk", "low"))).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("proposed");
        decide(instance, "carol", "approve");
    }

    @Test
    void anApprovalNeedsAReasonAndValuesTheTypeAccepts() throws Exception {
        deploy("apl/kyc-address-change.apl.yaml");
        String instance = change("kyc_address_change", "alice", Map.of("new_country", "Congo"));
        complete(instance, "alice", Map.of());
        assertThatThrownBy(() -> decide(instance, "bob", "approve")).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("reason");
        decide(instance, "bob", "correct");
        complete(instance, "alice", Map.of("reason", "Moved"));
        assertThatThrownBy(() -> decide(instance, "bob", "approve")).isInstanceOf(ProcessEngineException.class)
                .hasMessageContaining("country");
        decide(instance, "bob", "correct");
        complete(instance, "alice", Map.of("new_country", "BE"));
        decide(instance, "bob", "approve");
        assertThat(summary()).containsEntry("headVersion", 2).containsEntry("businessKey", KEY);
    }

    @Test
    void personalDataStaysEncryptedInTheRequestAndTheVersion() throws Exception {
        deploy("apl/kyc-address-change.apl.yaml");
        String instance = change("kyc_address_change", "alice", Map.of("reason", "Moved", "new_address",
                Map.of("street", "1 rue Neuve", "city", "Bruxelles")));
        complete(instance, "alice", Map.of());
        assertThat(jdbc.queryForObject("SELECT patch_json FROM entity_change_requests WHERE instance_id = ?",
                String.class, instance)).contains("/address").contains("$pii").doesNotContain("Neuve");
        decide(instance, "bob", "approve");
        assertThat(jdbc.queryForList("SELECT content_json FROM entity_versions WHERE entity_id = ? ORDER BY version",
                String.class, entityId)).hasSize(2).noneMatch(content -> content.contains("Neuve")
                        || content.contains("Kabila"));
        Map<String, Object> data = cast(((Map<?, ?>) get("/entities/" + entityId + "/versions/2").get("content"))
                .get("data"));
        assertThat(data.get("address")).isEqualTo(Map.of("street", "1 rue Neuve", "city", "Bruxelles"));
        assertThat(data).containsEntry("full_name", "Amina Kabila").containsEntry("country", "CD");
        // Readers who may not see personal data see that the field changed, not its values.
        ResponseEntity<Map<String, Object>> hidden = rest.exchange("/v1/projects/{p}/entities/{e}/diff?from=1&to=2",
                HttpMethod.GET, new HttpEntity<>(headers(viewer())), MAP, projectId, entityId);
        assertThat(hidden.getStatusCode()).as("%s", hidden.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(hidden.getBody().toString()).contains("address").doesNotContain("Neuve").doesNotContain("Fleuve");
    }

    @Test
    void aFieldLeftAloneStaysAndANullClearsAnOptionalOne() throws Exception {
        deploy("apl/kyc-address-change.apl.yaml");
        String nothing = change("kyc_address_change", "alice", Map.of("reason", "No change", "new_country", "CD"));
        complete(nothing, "alice", Map.of());
        decide(nothing, "bob", "approve");
        assertThat(summary()).containsEntry("headVersion", 1);
        assertThat(requests().getFirst()).containsEntry("status", "ABANDONED");

        Map<String, Object> cleared = new HashMap<>(Map.of("reason", "Gone"));
        cleared.put("new_address", null);
        String instance = change("kyc_address_change", "alice", cleared);
        complete(instance, "alice", Map.of());
        decide(instance, "bob", "approve");
        Map<?, ?> content = (Map<?, ?>) get("/entities/" + entityId + "/versions/2").get("content");
        assertThat((Map<String, Object>) cast(content.get("data"))).doesNotContainKey("address")
                .containsEntry("country", "CD");
        assertThat((Map<String, Object>) cast(content.get("provenance"))).doesNotContainKey("address");

        cleared.remove("new_address");
        cleared.put("new_country", null);
        String required = change("kyc_address_change", "alice", cleared);
        complete(required, "alice", Map.of());
        assertThatThrownBy(() -> decide(required, "bob", "approve")).hasMessageContaining("country");
    }

    @Test
    void theDeploymentRefusesWhatTheTypeDoesNotAllow() throws Exception {
        String address = text("apl/kyc-address-change.apl.yaml");
        refused(address.replace("country: ${new_country}", "risk_level: ${new_country}"),
                "/metadata/entity/mapping/risk_level", "may not change 'risk_level'");
        refused(address.replace("key: kyc_address_change", "key: kyc_other"), "/metadata/entity/type",
                "does not list 'kyc_other'");
        refused(text("apl/kyc-risk-review.apl.yaml").replace("      - { node: second_review, accept: approve }\n", ""),
                "/metadata/entity/approved_by", "2 approvals");
        // 1 approval is the minimum of the process, but a sensitive field needs 2.
        store("resources", "customer_kyc.entity.yaml", "ENTITY_TYPE", "application/yaml",
                text("entity/customer_kyc.entity.yaml").replace("      approvals: { min: 2, four_eyes: true }\n", ""));
        refused(text("apl/kyc-risk-review.apl.yaml").replace("      - { node: second_review, accept: approve }\n", ""),
                "/metadata/entity/approved_by", "sensitive");
    }

    @Test
    void aProcessPinnedToAnOlderTypeMustBeRedeployed() throws Exception {
        deploy("apl/kyc-address-change.apl.yaml");
        store("resources", "customer_kyc.entity.yaml", "ENTITY_TYPE", "application/yaml",
                text("entity/customer_kyc.entity.yaml").replace("name: Customer KYC file", "name: Renamed"));
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", RAISE);
        complete(instance, "alice", Map.of());
        decide(instance, "bob", "approve");
        decide(instance, "carol", "approve");
        ResponseEntity<Map<String, Object>> old = start("kyc_address_change", Map.of());
        assertThat(old.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(old.getBody().toString()).contains("redeploy");
        deploy("apl/kyc-address-change.apl.yaml");
        assertThat(start("kyc_address_change", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void anEditedEntityIsNotChanged() throws Exception {
        deploy("apl/kyc-address-change.apl.yaml");
        String instance = change("kyc_address_change", "alice", Map.of("reason", "Moved", "new_country", "BE"));
        complete(instance, "alice", Map.of());
        jdbc.update("UPDATE entity_versions SET content_json = REPLACE(content_json, '\"medium\"', '\"low\"')"
                + " WHERE entity_id = ?", entityId);
        assertThatThrownBy(() -> decide(instance, "bob", "approve")).hasMessageContaining("integrity");
        assertThat(engine.getProcessInstanceById(instance).isCompleted()).isFalse();
    }

    @Test
    void theApiOpensListsAndExplainsAChange() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        List<Map<String, Object>> processes = rest.exchange("/v1/projects/{p}/entities/{e}/change-processes",
                HttpMethod.GET, new HttpEntity<>(headers("alice")), LIST, projectId, entityId).getBody();
        assertThat(processes).singleElement().satisfies(process -> assertThat(process)
                .containsEntry("key", "kyc_risk_review").containsEntry("fields", List.of("risk_level")));

        ResponseEntity<Map<String, Object>> opened = rest.exchange(
                "/v1/projects/{p}/entities/{e}/change-requests", HttpMethod.POST, new HttpEntity<>(
                        Map.of("process", "kyc_risk_review", "variables", RAISE), headers("alice")), MAP, projectId,
                entityId);
        assertThat(opened.getStatusCode()).as("%s", opened.getBody()).isEqualTo(HttpStatus.OK);
        String instance = (String) opened.getBody().get("processInstanceId");
        Map<String, Object> request = get("/entities/" + entityId + "/change-requests/"
                + opened.getBody().get("changeRequestId"));
        assertThat(request).containsEntry("status", "OPEN").containsEntry("baseVersion", 1)
                .containsEntry("processKey", "kyc_risk_review").containsEntry("instanceId", instance)
                .containsEntry("reason", "New sanctions list").containsEntry("approvalsNeeded", 2);
        assertThat((List<Map<String, Object>>) cast(request.get("fields"))).singleElement().satisfies(field ->
                assertThat(field).containsEntry("name", "risk_level").containsEntry("before", "medium")
                        .containsEntry("after", "high").containsEntry("changed", true));

        assertThat(rest.exchange("/v1/projects/{p}/entities/{e}/change-requests", HttpMethod.POST, new HttpEntity<>(
                Map.of("process", "kyc_onboarding"), headers("alice")), MAP, projectId, entityId).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(rest.exchange("/v1/projects/{p}/entities/{e}/change-requests", HttpMethod.POST, new HttpEntity<>(
                Map.of("process", "kyc_risk_review"), headers(viewer())), MAP, projectId, entityId).getStatusCode()
                .is4xxClientError()).isTrue();

        // The instance shows the same change, and a task says what its user may do.
        assertThat((Map<String, Object>) cast(get("/instances/" + instance + "/entity").get("change")))
                .containsEntry("id", opened.getBody().get("changeRequestId"));
        complete(instance, "alice", Map.of());
        String task = open(instance);
        assertThat(get("/tasks/" + task)).containsEntry("entityChange", true);
        Map<String, Object> view = get("/tasks/" + task + "/entity-change");
        assertThat(view).containsEntry("approveOutcome", "approve").containsEntry("refusal", "REQUESTER");
        assertThat((Map<String, Object>) cast(view.get("change"))).containsEntry("requestedBy", "alice");
    }

    @Test
    void aFormKeepsOnlyTheFieldsTheProcessMayChange() throws Exception {
        store("forms", "customer.json", "FORM", "application/json", """
                { "entityType": "customer_kyc", "fields": [
                  { "id": "full_name", "type": "string", "label": "Name", "required": true, "entityField": "full_name" },
                  { "id": "country", "type": "string", "label": "Country", "required": true, "entityField": "country" },
                  { "id": "risk", "type": "select", "label": "Risk", "entityField": "risk_level" },
                  { "id": "reason", "type": "textarea", "label": "Reason", "required": true }],
                  "layout": { "sections": [{ "id": "main", "rows": [["full_name", "country"], ["risk"], ["reason"]] }] } }""");
        deploySource(text("apl/kyc-address-change.apl.yaml")
                .replace("    mapping:\n      address: ${new_address}\n      country: ${new_country}\n", "")
                .replace("description: Enter the new address", "description: Enter it\n      formKey: customer"));
        String instance = change("kyc_address_change", "alice", Map.of());
        Map<String, Object> form = get("/tasks/" + open(instance) + "/form");
        Map<String, Object> schema = cast(form.get("schema"));
        assertThat((List<Map<String, Object>>) cast(schema.get("fields"))).extracting(field -> field.get("id"))
                .containsExactly("country", "reason");
        assertThat(((Map<?, ?>) schema.get("layout")).get("sections").toString())
                .contains("[[country], [reason]]");
        // The current value prefills the form, and answers its "required" when the field is left alone.
        assertThat((List<Map<String, Object>>) cast(((Map<?, ?>) get("/tasks/" + open(instance) + "/entity-change")
                .get("change")).get("fields"))).filteredOn(field -> field.get("name").equals("country"))
                .singleElement().satisfies(field -> assertThat(field).containsEntry("before", "CD")
                        .containsEntry("changed", false));
        complete(instance, "alice", Map.of("reason", "Checked"));
        decide(instance, "bob", "correct");
        complete(instance, "alice", Map.of("country", "BE"));
        decide(instance, "bob", "approve");
        assertThat(((Map<?, ?>) ((Map<?, ?>) get("/entities/" + entityId + "/versions/2").get("content")).get("data"))
                .get("country")).isEqualTo("BE");
    }

    @Test
    void aPrefilledPersonalValueIsNotCopiedIntoTheVariables() throws Exception {
        store("resources", "customer_kyc.entity.yaml", "ENTITY_TYPE", "application/yaml",
                text("entity/customer_kyc.entity.yaml").replace("fields: [address, country]",
                        "fields: [full_name, country]"));
        store("forms", "customer.json", "FORM", "application/json", """
                { "entityType": "customer_kyc", "fields": [
                  { "id": "full_name", "type": "string", "label": "Name", "required": true, "entityField": "full_name" },
                  { "id": "country", "type": "string", "label": "Country", "required": true, "entityField": "country" },
                  { "id": "reason", "type": "textarea", "label": "Reason", "required": true }] }""");
        deploySource(text("apl/kyc-address-change.apl.yaml")
                .replace("    mapping:\n      address: ${new_address}\n      country: ${new_country}\n", "")
                .replace("description: Enter the new address", "description: Enter it\n      formKey: customer"));
        String instance = change("kyc_address_change", "alice", Map.of());
        complete(instance, "alice", Map.of("full_name", "Amina Kabila", "country", "BE", "reason", "Moved"));
        assertThat(engine.getProcessInstanceById(instance).getVariables()).containsEntry("country", "BE")
                .doesNotContainKey("full_name");
        decide(instance, "bob", "correct");

        // Without a role that reads personal data, the task shows the proposed name but not the current one.
        complete(instance, "alice", Map.of("full_name", "Amina Mobutu"));
        Map<String, Object> seen = cast(rest.exchange("/v1/projects/{p}/tasks/{t}/entity-change", HttpMethod.GET,
                new HttpEntity<>(headers(viewer())), MAP, projectId, open(instance)).getBody().get("change"));
        assertThat(seen.toString()).contains("Mobutu").doesNotContain("Kabila");
        Map<String, Object> hidden = rest.exchange("/v1/projects/{p}/entities/{e}/change-requests/{r}",
                HttpMethod.GET, new HttpEntity<>(headers(viewer())), MAP, projectId, entityId, seen.get("id")).getBody();
        assertThat(hidden.toString()).contains("full_name").doesNotContain("Mobutu").doesNotContain("Kabila");
        decide(instance, "bob", "approve");
        assertThat(((Map<?, ?>) ((Map<?, ?>) get("/entities/" + entityId + "/versions/2").get("content")).get("data"))
                .get("full_name")).isEqualTo("Amina Mobutu");
    }

    /** The exit demo of B4. */
    @Test
    void anAgentProposesAndTwoPeopleApprove() throws Exception {
        deploySource(text("apl/kyc-risk-review.apl.yaml").replace("type: human-input\n      description: Propose the"
                + " new risk level\n      assignees: [kyc]", "type: agent\n      model: gemini-3.6-flash\n"
                + "      prompt: Assess ${customer.key}\n      result_variable: proposal")
                .replace("${proposed_risk}", "${proposal.risk_level}").replace("${reason}", "${proposal.reason}"));
        String instance = change("kyc_risk_review", "alice", Map.of());
        var task = workers.fetchAndLock(new FetchAndLockRequest("w", List.of("abada:agent"), 60_000L)).getFirst();
        IdentityContext.set(new Identity("risk-agent", List.of()));
        try {
            workers.complete(task.id(), "w", Map.of("proposal",
                    Map.of("risk_level", "high", "reason", "New sanctions list")));
        } finally {
            IdentityContext.clear();
        }
        Map<String, Object> change = cast(get("/instances/" + instance + "/entity").get("change"));
        assertThat(change).containsEntry("requestedBy", "alice").containsEntry("proposedBy", List.of("risk-agent"));
        assertThatThrownBy(() -> decide(instance, "alice", "approve")).hasMessageContaining("asked for this change");
        decide(instance, "bob", "approve");
        decide(instance, "carol", "approve");
        assertThat(summary()).containsEntry("headVersion", 2);
    }

    @Test
    void aReplayReadsTheVersionTheChangeStartedFrom() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        String instance = change("kyc_risk_review", "alice", RAISE);
        ReplayRunner.Result result = new ReplayRunner().run(new AplParser().parse(bytes("apl/kyc-risk-review.apl.yaml")),
                RAISE, (activityId, work, inputs) -> {
                    throw new IllegalStateException("no agent here");
                }, activityId -> Optional.empty(), attachments.replay(projectId, instance), Optional.of(KEY));
        assertThat(result.stoppedAt()).isEqualTo("propose");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM entity_change_requests WHERE entity_id = ?",
                Integer.class, entityId)).isEqualTo(1);
    }

    @Test
    void aProcessThatChangesAnEntityCannotBeCalled() throws Exception {
        deploy("apl/kyc-risk-review.apl.yaml");
        assertThatThrownBy(() -> deploySource("""
                version: abada.io/v1
                metadata: { key: caller, name: Caller }
                flow:
                  entry: start
                  nodes:
                    - { id: start, type: webhook, next: call }
                    - { id: call, type: call-process, process: kyc_risk_review, outputs: { a: a }, next: done }
                    - { id: done, type: end }
                """)).isInstanceOf(BpmnValidationException.class).hasMessageContaining("starts on an entity");
    }

    private void refused(String source, String path, String message) {
        assertThatThrownBy(() -> deploySource(source)).isInstanceOfSatisfying(BpmnValidationException.class,
                error -> assertThat(error.getIssues()).anySatisfy(issue -> {
                    assertThat(issue.code()).isEqualTo("ABADA-APL-ENTITY-005");
                    assertThat(issue.path()).isEqualTo(path);
                    assertThat(issue.message()).contains(message);
                }));
    }

    private String change(String process, String user, Map<String, Object> variables) {
        return engine.startProcess(projectId, process, user, variables, KEY).getId();
    }

    private ResponseEntity<Map<String, Object>> start(String process, Map<String, Object> variables) {
        return rest.exchange("/v1/projects/{p}/processes/{k}/start?entityKey=" + KEY, HttpMethod.POST,
                new HttpEntity<>(variables, headers("alice")), MAP, projectId, process);
    }

    private void complete(String instance, String user, Map<String, Object> values) {
        engine.completeTask(open(instance), user, List.of("kyc"), values);
    }

    private void decide(String instance, String user, String outcome) {
        engine.decideTask(open(instance), user, List.of("kyc"), outcome, "because", Map.of());
    }

    private String open(String instance) {
        return tasks.getTasksForProcessInstance(instance).stream().filter(task -> !task.isCompleted())
                .findFirst().orElseThrow().getId();
    }

    private Map<String, Object> summary() {
        return get("/entities/" + entityId);
    }

    private List<Map<String, Object>> requests() {
        return rest.exchange("/v1/projects/{p}/entities/{e}/change-requests", HttpMethod.GET,
                new HttpEntity<>(headers("alice")), LIST, projectId, entityId).getBody();
    }

    private Map<String, Object> get(String path) {
        ResponseEntity<Map<String, Object>> response = rest.exchange("/v1/projects/" + projectId + path,
                HttpMethod.GET, new HttpEntity<>(headers("alice")), MAP);
        assertThat(response.getStatusCode()).as("%s", response.getBody()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    /** A member of the project who may read it but not its personal data. */
    private String viewer() {
        return viewer("victor");
    }

    private String viewer(String user) {
        rest.exchange("/v1/projects", HttpMethod.GET, new HttpEntity<>(headers(user)), Object.class);
        String principal = jdbc.queryForObject("SELECT id FROM principals WHERE username = ?", String.class, user);
        if (jdbc.queryForObject("SELECT COUNT(*) FROM project_members WHERE principal_id = ?", Integer.class,
                principal) == 0) {
            jdbc.update("INSERT INTO project_members (id, project_id, principal_id, created_at, created_by,"
                    + " entity_version) VALUES (?, ?, ?, CURRENT_TIMESTAMP, 'alice', 0)", user + "-member", projectId,
                    principal);
            jdbc.update("INSERT INTO project_member_roles (member_id, role_name) VALUES (?, 'VIEWER')",
                    user + "-member");
        }
        return user;
    }

    private void deploy(String fixture) throws Exception {
        engine.deploy(projectId, new ByteArrayInputStream(bytes(fixture)));
    }

    private void deploySource(String source) {
        engine.deploy(projectId, new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)));
    }

    private String project() {
        return (String) rest.exchange("/v1/projects", HttpMethod.POST, new HttpEntity<>(
                Map.of("slug", "change-" + System.nanoTime(), "name", "change", "description", ""),
                headers("alice")), MAP).getBody().get("id");
    }

    private void store(String folder, String name, String kind, String contentType, String content) {
        List<Map<String, Object>> tree = rest.exchange("/v1/projects/{p}/tree", HttpMethod.GET,
                new HttpEntity<>(headers("alice")), LIST, projectId).getBody();
        String id = tree.stream().filter(node -> "FOLDER".equals(node.get("kind")) && folder.equals(node.get("name")))
                .map(node -> (String) node.get("id")).findFirst().orElseThrow();
        Map<String, Object> body = Map.of("name", name, "folderId", id, "kind", kind, "contentType", contentType,
                "contentBase64", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
        Optional<String> existing = jdbc.queryForList("SELECT id FROM project_resources WHERE project_id = ?"
                + " AND name = ?", String.class, projectId, name).stream().findFirst();
        if (existing.isPresent()) {
            jdbc.update("UPDATE project_resources SET content = ? WHERE id = ?",
                    content.getBytes(StandardCharsets.UTF_8), existing.get());
            return;
        }
        assertThat(rest.exchange("/v1/projects/{p}/resources", HttpMethod.POST, new HttpEntity<>(body,
                headers("alice")), MAP, projectId).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object value) {
        return (T) value;
    }

    private static HttpHeaders headers(String user) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", user);
        headers.set("X-Groups", "kyc");
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private static String text(String name) throws Exception {
        return new String(bytes(name), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String name) throws Exception {
        try (InputStream in = EntityChangeTest.class.getClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }
}
