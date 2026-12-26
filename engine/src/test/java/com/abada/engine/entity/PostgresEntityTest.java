package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.api.ApiException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.TaskManager;
import com.abada.engine.dto.ProjectTreeNodeDTO;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.project.ProjectService;
import com.abada.engine.project.ProjectTreeService;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL is the reference for Business Entities (B2): sealing commits with
 * the completing command, {@code entity_versions}, {@code entity_types} and
 * {@code entity_links} refuse UPDATE and DELETE for every role, and an entity
 * still verifies after an engine restart (signing key read back from the
 * database, pii decrypted with the stored data key).
 */
@Testcontainers
class PostgresEntityTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("abada_entities").withUsername("abada").withPassword("abada");

    @Test
    void aSealedEntityIsAppendOnlyAndVerifiesAfterARestart() throws Exception {
        String projectId;
        String entityId;
        String readerId;
        try (ConfigurableApplicationContext context = start()) {
            projectId = sealedCustomer(context, "kyc");
            AbadaEngine engine = context.getBean(AbadaEngine.class);
            engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-complaint.apl.yaml")));
            readerId = engine.startProcess(projectId, "kyc_complaint", "alice",
                    Map.of("customer_ref", "KYC-CD-000001")).getId();
            EntityReader reader = context.getBean(EntityReader.class);
            EntityReader.EntitySummary entity = reader.list(projectId, "customer_kyc", null, 0, 10).getFirst();
            assertThat(entity.businessKey()).isEqualTo("KYC-CD-000001");
            entityId = entity.id();
            assertThat(reader.verify(projectId, entityId).orElseThrow().valid()).isTrue();

            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            String id = entityId;
            assertThatThrownBy(() -> jdbc.update("UPDATE entity_versions SET reason = 'edited' WHERE entity_id = ?", id))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM entity_versions WHERE entity_id = ?", id))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM entity_types WHERE type_key = 'customer_kyc'"))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("UPDATE entity_links SET role = 'READ_BY' WHERE entity_id = ?", id))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
        }

        try (ConfigurableApplicationContext context = start()) {
            EntityReader reader = context.getBean(EntityReader.class);
            assertThat(reader.verify(projectId, entityId).orElseThrow().valid()).isTrue();
            assertThat(reader.version(projectId, entityId, 1, true).orElseThrow().content()
                    .path("data").path("full_name").asText()).isEqualTo("Amina Kabila");
            // B3: the version an instance read is still there, and still pinned.
            assertThat(context.getBean(EntityAttachService.class).attached(projectId, readerId)).singleElement()
                    .satisfies(read -> {
                        assertThat(read.version()).isEqualTo(1);
                        assertThat(read.activityId()).isEqualTo("load_customer");
                    });
        }
    }

    /** B4: two change processes race for one entity, and an approval survives a restart. */
    @Test
    void oneOfTwoConcurrentChangesWinsAndItsApprovalsSurviveARestart() throws Exception {
        String projectId;
        String entityId;
        String instanceId;
        try (ConfigurableApplicationContext context = start()) {
            projectId = sealedCustomer(context, "kyc-change");
            AbadaEngine engine = context.getBean(AbadaEngine.class);
            engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-risk-review.apl.yaml")));
            engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-address-change.apl.yaml")));
            Map<String, Object> inputs = Map.of("proposed_risk", "high", "reason", "Review");
            CountDownLatch together = new CountDownLatch(1);
            List<Future<Object>> starts = new ArrayList<>();
            try (var pool = Executors.newFixedThreadPool(2)) {
                for (String process : List.of("kyc_risk_review", "kyc_risk_review")) {
                    starts.add(pool.submit(() -> {
                        together.await();
                        try {
                            return engine.startProcess(projectId, process, "alice", inputs, "KYC-CD-000001").getId();
                        } catch (ApiException refused) {
                            return refused.status();
                        }
                    }));
                }
                together.countDown();
            }
            List<Object> results = List.of(starts.get(0).get(), starts.get(1).get());
            assertThat(results).filteredOn(HttpStatus.CONFLICT::equals).hasSize(1);
            instanceId = (String) results.stream().filter(String.class::isInstance).findFirst().orElseThrow();
            decide(context, instanceId, "alice", null);
            decide(context, instanceId, "bob", "approve");

            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            entityId = jdbc.queryForObject("SELECT entity_id FROM entity_change_requests WHERE instance_id = ?",
                    String.class, instanceId);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM entity_change_requests WHERE entity_id = ?",
                    Integer.class, entityId)).isEqualTo(1);
            assertThatThrownBy(() -> jdbc.update("UPDATE entity_change_decisions SET actor = 'mallory'"))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM entity_change_decisions"))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
        }

        try (ConfigurableApplicationContext context = start()) {
            decide(context, instanceId, "carol", "approve");
            EntityReader reader = context.getBean(EntityReader.class);
            assertThat(reader.verify(projectId, entityId).orElseThrow()).satisfies(checked -> {
                assertThat(checked.valid()).isTrue();
                assertThat(checked.headVersion()).isEqualTo(2);
            });
            var data = reader.version(projectId, entityId, 2, true).orElseThrow().content().path("data");
            assertThat(data.path("risk_level").asText()).isEqualTo("high");
            assertThat(data.path("full_name").asText()).isEqualTo("Amina Kabila");
            assertThat(context.getBean(EntityChangeService.class).list(projectId, entityId)).singleElement()
                    .satisfies(change -> assertThat(change.status()).isEqualTo("COMMITTED"));
        }
    }

    /** One instance seals several entities at its steps, and one at most when it completes. */
    @Test
    void anInstanceCreatesSeveralEntitiesOnItsWay() throws Exception {
        String projectId;
        String instanceId;
        try (ConfigurableApplicationContext context = start()) {
            projectId = sealedCustomer(context, "kyc-create");
            AbadaEngine engine = context.getBean(AbadaEngine.class);
            engine.deploy(projectId, new ByteArrayInputStream("""
                    version: abada.io/v1
                    metadata: { key: twins, name: Twins }
                    flow:
                      entry: start
                      nodes:
                        - { id: start, type: webhook, next: first }
                        - { id: first, type: entity-create, entity_type: customer_kyc, mapping: { full_name: "${a}", country: "${c}" }, result_variable: one, append_to: all, next: second }
                        - { id: second, type: entity-create, entity_type: customer_kyc, mapping: { full_name: "${b}", country: "${c}" }, result_variable: two, append_to: all, next: wait }
                        - { id: wait, type: human-input, description: Wait, assignees: [kyc], next: done }
                        - { id: done, type: end }
                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            instanceId = engine.startProcess(projectId, "twins", "alice", Map.of("a", "Zoe", "b", "Max", "c", "BE"))
                    .getId();

            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            String sealed = jdbc.queryForObject("SELECT created_by_instance_id FROM entities WHERE project_id = ?"
                    + " AND created_by_activity_id IS NULL", String.class, projectId);
            assertThatThrownBy(() -> jdbc.update("UPDATE entities SET created_by_activity_id = NULL,"
                    + " created_by_instance_id = ? WHERE business_key = 'KYC-BE-000002'", sealed))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("uk_entities_sealed_by");
        }
        try (ConfigurableApplicationContext context = start()) {
            // The instance, its list and what it created outlive a restart.
            assertThat((List<?>) context.getBean(AbadaEngine.class).getProcessInstanceById(instanceId)
                    .getVariable("all")).hasSize(2);
            assertThat(context.getBean(EntityAttachService.class).created(projectId, instanceId))
                    .extracting(EntityAttachService.AttachedEntity::businessKey)
                    .containsExactly("KYC-BE-000002", "KYC-BE-000003");
            decide(context, instanceId, "alice", null);
            EntityReader reader = context.getBean(EntityReader.class);
            assertThat(reader.list(projectId, "customer_kyc", null, 0, 10)).hasSize(3).allSatisfy(entity ->
                    assertThat(reader.verify(projectId, entity.id()).orElseThrow().valid()).isTrue());
        }
    }

    private static void decide(ConfigurableApplicationContext context, String instanceId, String user,
            String outcome) {
        AbadaEngine engine = context.getBean(AbadaEngine.class);
        String task = context.getBean(TaskManager.class).getTasksForProcessInstance(instanceId).stream()
                .filter(open -> !open.isCompleted()).findFirst().orElseThrow().getId();
        if (outcome == null) engine.completeTask(task, user, List.of("kyc"), Map.of());
        else engine.decideTask(task, user, List.of("kyc"), outcome, null, Map.of());
    }

    /** A project where customer KYC-CD-000001 is sealed. */
    private static String sealedCustomer(ConfigurableApplicationContext context, String slug) throws Exception {
        context.getBean(DatabaseTestHelper.class).cleanup();
        PrincipalEntity alice = new PrincipalEntity();
        alice.setId("alice-id");
        alice.setIssuer("test");
        alice.setSubjectId("alice-id");
        alice.setUsername("alice");
        alice.setFirstSeenAt(Instant.now());
        alice.setLastSeenAt(Instant.now());
        context.getBean(PrincipalRepository.class).save(alice);
        IdentityContext.set(new Identity("alice-id", "alice", List.of("abada-admin")));
        try {
            String projectId = context.getBean(ProjectService.class).create(slug, "KYC", "").getId();
            ProjectTreeService trees = context.getBean(ProjectTreeService.class);
            String resources = trees.tree(projectId).stream()
                    .filter(node -> "FOLDER".equals(node.kind()) && "resources".equals(node.name()))
                    .map(ProjectTreeNodeDTO::id).findFirst().orElseThrow();
            trees.createResource(projectId, resources, "customer_kyc.entity.yaml", "application/yaml",
                    ProjectResourceEntity.Kind.ENTITY_TYPE, resource("entity/customer_kyc.entity.yaml"));
            AbadaEngine engine = context.getBean(AbadaEngine.class);
            engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
            String instanceId = engine.startProcess(projectId, "kyc_onboarding", "alice", Map.of("applicant",
                    Map.of("name", "Amina Kabila", "country", "CD", "address",
                            Map.of("street", "12 avenue du Fleuve", "city", "Kinshasa")))).getId();
            String taskId = context.getBean(TaskManager.class).getTasksForProcessInstance(instanceId)
                    .getFirst().getId();
            engine.completeTask(taskId, "alice", List.of("kyc"), Map.of("risk_level", "medium"));
            return projectId;
        } finally {
            IdentityContext.clear();
        }
    }

    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(AbadaEngineApplication.class)
                .web(WebApplicationType.SERVLET)
                .initializers(context -> TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                        "server.port=0",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.datasource.driver-class-name=org.postgresql.Driver",
                        "spring.datasource.hikari.maximum-pool-size=3",
                        "spring.datasource.hikari.minimum-idle=1",
                        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                        "spring.jpa.hibernate.ddl-auto=validate",
                        "spring.flyway.enabled=true",
                        "spring.task.scheduling.enabled=false",
                        "abada.outbox.dispatcher.enabled=false",
                        "abada.security.mode=disabled",
                        "abada.insight.llm.base-url=http://llm.test.invalid/v1",
                        "abada.insight.llm.api-key=test-key",
                        "otel.sdk.disabled=true",
                        "management.tracing.enabled=false",
                        "management.otlp.metrics.export.enabled=false"))
                .run("--spring.profiles.active=test");
    }

    private static byte[] resource(String name) throws Exception {
        try (InputStream in = PostgresEntityTest.class.getClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }
}
