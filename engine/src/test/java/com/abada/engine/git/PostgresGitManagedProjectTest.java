package com.abada.engine.git;

import static com.abada.engine.git.GitFixture.apl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.core.versioning.DefinitionVersionService;
import com.abada.engine.core.versioning.DefinitionVersionService.Version;
import com.abada.engine.dto.ProjectTreeNodeDTO;
import com.abada.engine.git.GitLinkService.GitLink;
import com.abada.engine.git.GitLinkService.LinkRequest;
import com.abada.engine.git.GitLinkService.Status;
import com.abada.engine.git.GitSyncWorker.Outcome;
import com.abada.engine.insight.InsightProposalService;
import com.abada.engine.persistence.entity.InsightProposalEntity;
import com.abada.engine.persistence.entity.InsightProposalReviewEntity.Decision;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.AuthType;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.InsightProposalRepository;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.persistence.repository.ProcessDefinitionRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.project.ProjectConstants;
import com.abada.engine.project.ProjectDocumentService;
import com.abada.engine.project.ProjectService;
import com.abada.engine.project.ProjectTreeService;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Git sync G3 on PostgreSQL: a project that follows a branch (m6-task-specs.md, G3 acceptance). */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class,
        properties = { "abada.git.sync.enabled=false", "abada.git.allowed-schemes=file,https,ssh" })
@ActiveProfiles("test")
class PostgresGitManagedProjectTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("abada_git").withUsername("abada").withPassword("abada");

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    private static final String LOAN = "processes/loan.apl.yaml";
    private static final String TRIAGE = "processes/triage.apl.yaml";

    @Autowired GitLinkService links;
    @Autowired GitSyncWorker worker;
    @Autowired ProjectService projects;
    @Autowired ProjectDocumentService documents;
    @Autowired ProjectTreeService trees;
    @Autowired ProjectArchiveService archives;
    @Autowired ProjectProcessDocumentRepository documentRepository;
    @Autowired ProcessDefinitionRepository definitions;
    @Autowired DefinitionVersionService versions;
    @Autowired InsightProposalService proposalService;
    @Autowired InsightProposalRepository proposals;
    @Autowired PrincipalRepository principals;
    @Autowired DatabaseTestHelper database;
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;

    @TempDir Path temp;
    private GitFixture repo;
    private String project;

    @BeforeEach
    void setUp() throws Exception {
        database.cleanup();
        signInAsOwner();
        repo = new GitFixture(Files.createDirectory(temp.resolve("loans")));
        project = projects.create("loans", "Loans", "").getId();
    }

    @AfterEach
    void tearDown() {
        repo.close();
        IdentityContext.clear();
    }

    @Test
    void aPushIsDeployedToItsProjectWithItsShaAndOnlyChangedProcessesGetAVersion() throws Exception {
        String first = repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), TRIAGE, apl("triage", "triage.v1"),
                "README.md", "# Loans", "src/Main.java", "class Main {}"));
        GitLink linked = link(false);
        assertThat(linked.status()).isEqualTo(Status.PENDING);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);

        Version loan = versions.versions(project, "loan").getFirst();
        assertThat(loan.source().commit()).isEqualTo(first);
        assertThat(loan.source().ref()).isEqualTo("main");
        assertThat(loan.source().repository()).isEqualTo(repo.url());
        assertThat(loan.deployedBy()).isEqualTo("git-sync");
        assertThat(definitions.findFirstByProjectIdAndProcessKeyOrderByVersionDesc(
                ProjectConstants.DEFAULT_PROJECT_ID, "loan")).isEmpty();
        assertThat(links.get(project)).satisfies(state -> {
            assertThat(state.status()).isEqualTo(Status.SYNCED);
            assertThat(state.commit()).isEqualTo(first);
            assertThat(state.commitMessage()).isEqualTo("First");
            assertThat(state.drift()).isEmpty();
            assertThat(state.webhookSecret()).isNull();
        });
        assertThat(worker.runOnce("a")).as("not due before its interval").isNull();

        // Twice the same file by hand, with no manifest to update: the branch always wins.
        for (String version : List.of("loan.v2", "loan.v3")) {
            String next = repo.commit(version, Map.of(LOAN, apl("loan", version)));
            assertThat(sync()).isEqualTo(Outcome.APPLIED);
            assertThat(versions.versions(project, "loan").getFirst().source().commit()).isEqualTo(next);
        }
        assertThat(versions.versions(project, "loan")).hasSize(3);
        assertThat(versions.versions(project, "triage")).singleElement()
                .satisfies(version -> assertThat(version.source().commit()).isEqualTo(first));
        assertThat(sync()).isEqualTo(Outcome.UNCHANGED);
        assertThat(audits("project.git.sync")).hasSize(3);
        assertThat(audits("process.deploy")).hasSize(4).allMatch(details -> details.contains("sourceCommit"));
    }

    @Test
    void aPushThatFailsValidationDeploysNothingAndShowsTheError() throws Exception {
        String good = repo.commit("Good", Map.of(LOAN, apl("loan", "loan.v1"), TRIAGE, apl("triage", "triage.v1")));
        link(false);
        worker.runOnce("a");

        String bad = repo.commit("Bad", Map.of(LOAN, apl("loan", "loan.v2"),
                TRIAGE, apl("triage", "triage.v2").replace("next: end", "next: nowhere")));
        assertThat(sync()).isEqualTo(Outcome.REFUSED);
        assertThat(versions.versions(project, "loan")).hasSize(1);
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow().getAplSource())
                .contains("loan.v1");
        assertThat(links.get(project)).satisfies(state -> {
            assertThat(state.status()).isEqualTo(Status.FAILED);
            assertThat(state.commit()).isEqualTo(good);
            assertThat(state.error().commit()).isEqualTo(bad);
            assertThat(state.error().message()).contains(TRIAGE, "nowhere");
        });

        // The branch has not moved: a scheduled check does not try the same commit again, a person may ask.
        makeDue();
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.UNCHANGED);
        assertThat(links.get(project).status()).isEqualTo(Status.FAILED);
        assertThat(sync()).isEqualTo(Outcome.REFUSED);

        // A process that parses but cannot be deployed is refused as a whole too.
        repo.commit("Missing child", Map.of(TRIAGE, apl("triage", "triage.v2"), "processes/refund.apl.yaml",
                GitFixture.resource("apl/call-refund.apl.yaml")));
        assertThat(sync()).isEqualTo(Outcome.REFUSED);
        assertThat(links.get(project).error().message()).contains("processes/refund.apl.yaml", "fraud_check");
        assertThat(versions.versions(project, "loan")).hasSize(1);

        // A called process in the same commit is deployed before its caller, whatever the names.
        String fixed = repo.commit("With child", Map.of("processes/z_check.apl.yaml",
                GitFixture.resource("apl/call-fraud-check.apl.yaml")));
        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        assertThat(links.get(project)).satisfies(state -> {
            assertThat(state.status()).isEqualTo(Status.SYNCED);
            assertThat(state.commit()).isEqualTo(fixed);
            assertThat(state.error()).isNull();
        });
        assertThat(versions.versions(project, "refund_with_check")).hasSize(1);
    }

    @Test
    void aGitManagedProjectRefusesEveryEditAndOtherProjectsDoNot() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), "forms/approve.json", "{\"fields\":[]}\n"));
        link(false);
        worker.runOnce("a");
        var document = documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow();
        long revision = document.getEntityVersion();
        String processes = folder(project, "processes");
        var form = trees.lookupForm(project, "approve").orElseThrow();
        assertThat(form.getKind()).isEqualTo(ProjectResourceEntity.Kind.FORM);

        refusedAsManaged(() -> documents.save(project, document.getId(), revision, "", apl("loan", "studio")));
        refusedAsManaged(() -> documents.create(project, "other", "", apl("other", "studio")));
        refusedAsManaged(() -> documents.rename(project, document.getId(), revision, "x.apl.yaml"));
        refusedAsManaged(() -> documents.move(project, document.getId(), revision, folder(project, "tests")));
        refusedAsManaged(() -> documents.archive(project, document.getId(), revision, true));
        refusedAsManaged(() -> documents.deploy(project, document.getId(), revision));
        refusedAsManaged(() -> trees.createFolder(project, processes, "sub"));
        refusedAsManaged(() -> trees.replaceResource(project, form.getId(), form.getEntityVersion(), "", new byte[1]));
        refusedAsManaged(() -> trees.deleteResource(project, form.getId()));
        refusedAsManaged(() -> trees.createResource(project, processes, "a.txt", "", null, new byte[1]));
        var exported = archives.export(project, false);
        refusedAsManaged(() -> archives.importFiles(project, exported.files(), exported.folders(), false));

        String other = projects.create("other", "Other", "").getId();
        documents.create(other, "loan", "", apl("loan", "studio"));
        assertThat(archives.importFiles(other, exported.files(), exported.folders(), true).conflicts()).isEmpty();

        links.unlink(project);
        documents.save(project, document.getId(), revision, "", apl("loan", "studio"));
        assertThat(links.get(project).linked()).isFalse();
        assertThat(audits("project.git.unlink")).hasSize(1);
    }

    @Test
    void theDefaultProjectAlsoRefusesPlainDeploymentsWhenItIsGitManaged() throws Exception {
        assertThat(deployOverHttp().getStatusCode()).isEqualTo(HttpStatus.OK);
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        IdentityContext.set(new Identity(null, "root", List.of("abada-admin")));
        links.link(ProjectConstants.DEFAULT_PROJECT_ID, request(true));
        var refused = deployOverHttp();
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(refused.getBody()).containsEntry("code", "GIT_MANAGED_PROJECT");
    }

    @Test
    void aRollbackWorksShowsTheDriftAndStandsUntilACommitChangesThatProcess() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), TRIAGE, apl("triage", "triage.v1")));
        link(false);
        worker.runOnce("a");
        repo.commit("Second", Map.of(LOAN, apl("loan", "loan.v2")));
        sync();

        versions.rollback(project, "loan", 1, "v2 rejects everyone", 2);
        assertThat(links.get(project).drift()).singleElement().satisfies(drift -> {
            assertThat(drift.processKey()).isEqualTo("loan");
            assertThat(drift.deployedVersion()).isEqualTo(3);
            assertThat(drift.rollbackOf()).isEqualTo(1);
            assertThat(drift.deployedBy()).isEqualTo("owner");
        });

        // A push about another process leaves the rollback alone.
        repo.commit("Triage only", Map.of(TRIAGE, apl("triage", "triage.v2")));
        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "triage")).hasSize(2);
        assertThat(versions.versions(project, "loan").getFirst().version()).isEqualTo(3);
        assertThat(links.get(project).drift()).hasSize(1);
        assertThat(audits("project.git.sync").getLast()).contains("\"keptRolledBack\":[\"loan\"]");

        String fix = repo.commit("Fix loan", Map.of(LOAN, apl("loan", "loan.v4")));
        sync();
        assertThat(versions.versions(project, "loan").getFirst()).satisfies(version -> {
            assertThat(version.version()).isEqualTo(4);
            assertThat(version.source().commit()).isEqualTo(fix);
        });
        assertThat(links.get(project).drift()).isEmpty();

        // Git catching up by reverting to the version in service is no drift either, and makes no new version.
        versions.rollback(project, "loan", 1, "again", 4);
        repo.commit("Revert loan", Map.of(LOAN, apl("loan", "loan.v1")));
        sync();
        assertThat(versions.versions(project, "loan").getFirst().version()).isEqualTo(5);
        assertThat(links.get(project).drift()).isEmpty();
    }

    @Test
    void theFirstSynchronisationNeverDropsStudioWorkUnlessAsked() throws Exception {
        documents.create(project, "loan", "", apl("loan", "studio"), folder(project, "processes"), "loan.apl.yaml");
        documents.create(project, "draft", "", apl("draft", "studio"), folder(project, "processes"), "draft.apl.yaml");
        repo.commit("First", Map.of(LOAN, apl("loan", "git")));
        link(false);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.REFUSED);
        assertThat(links.get(project).error().message()).contains("- processes/loan.apl.yaml",
                "- processes/draft.apl.yaml");
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow().getAplSource())
                .contains("studio");

        link(true);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow().getAplSource())
                .contains("git");
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "draft").orElseThrow().getStatus())
                .isEqualTo(ProjectProcessDocumentEntity.Status.ARCHIVED);
    }

    @Test
    void anExportedProjectCommittedAsIsLinksWithoutLosingAnything() throws Exception {
        documents.create(project, "loan", "Loans", apl("loan", "studio"), folder(project, "processes"),
                "loan.apl.yaml");
        trees.createFolder(project, folder(project, "processes"), "empty");
        Map<String, String> files = new HashMap<>();
        archives.export(project, false).files().forEach((path, bytes) ->
                files.put(path, new String(bytes, StandardCharsets.UTF_8)));
        repo.commit("Export", files);
        link(false);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        assertThat(archives.export(project, false).files().keySet()).isEqualTo(files.keySet());
        assertThat(new String(archives.export(project, false).files().get("abada.project.yaml"),
                StandardCharsets.UTF_8)).isEqualTo(files.get("abada.project.yaml"));
    }

    @Test
    void filesMovedRemovedAndReplacedInTheBranchAreTheSameInTheProject() throws Exception {
        String kyc = GitFixture.resource("entity/customer_kyc.entity.yaml");
        repo.commit("First", Map.of("processes/lending/loan.apl.yaml", apl("loan", "loan.v1"),
                TRIAGE, apl("triage", "triage.v1"), "media/old/logo.txt", "logo",
                "resources/a.entity.yaml", kyc, "resources/notes.json", "{}"));
        link(false);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        String loanId = documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow().getId();

        Map<String, String> change = new HashMap<>();
        change.put("processes/lending/loan.apl.yaml", null);
        change.put("processes/retail/loan.apl.yaml", apl("loan", "loan.v1"));
        change.put(TRIAGE, null);
        change.put("media/old/logo.txt", null);
        // The type's file now holds something else, and the type itself took the path of another file.
        change.put("resources/a.entity.yaml", null);
        change.put("resources/notes.json", null);
        change.put("resources/b.entity.yaml", kyc);
        change.put("abada.project.yaml", "format: abada-project/v1\nresources:\n  resources/b.entity.yaml:\n"
                + "    kind: ENTITY_TYPE\n");
        repo.commit("Reorganise", change);
        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        var exported = archives.export(project, false);
        assertThat(exported.files().keySet()).containsExactly("abada.project.yaml",
                "processes/retail/loan.apl.yaml", "resources/b.entity.yaml");
        assertThat(exported.folders()).contains("processes/retail").doesNotContain("processes/lending", "media/old");
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow().getId())
                .isEqualTo(loanId);
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "triage").orElseThrow().getStatus())
                .isEqualTo(ProjectProcessDocumentEntity.Status.ARCHIVED);
        assertThat(versions.versions(project, "loan")).as("a moved file is not a new version").hasSize(1);

        repo.commit("Triage is back", Map.of("processes/retail/sorting.apl.yaml", apl("triage", "triage.v2"), "resources/b.entity.yaml", "a: 1\n",
                "abada.project.yaml", "format: abada-project/v1\nresources:\n  resources/b.entity.yaml:\n"
                        + "    kind: RESOURCE\n"));
        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "triage").orElseThrow().getStatus())
                .isEqualTo(ProjectProcessDocumentEntity.Status.ACTIVE);
        assertThat(archives.documentPath(project, "triage")).contains("processes/retail/sorting.apl.yaml");
        assertThat(versions.versions(project, "triage")).hasSize(2);
    }

    @Test
    void anApprovedInsightProposalLeavesAsAPatchAndIsAdoptedByItsCommit() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), TRIAGE, apl("triage", "triage.v1")));
        link(false);
        worker.runOnce("a");
        long id = proposals.save(proposal(definitions.findFirstByProjectIdAndProcessKeyOrderByVersionDesc(project,
                "loan").orElseThrow())).getId();

        var reviewed = proposalService.review(project, id, "reviewer", List.of("lane:TECHNICAL"), Decision.APPROVE,
                "Good", null);
        assertThat(reviewed.getStatus()).isEqualTo(InsightProposalEntity.Status.APPROVED);
        assertThat(versions.versions(project, "loan")).as("nothing is adopted in place").hasSize(1);

        var response = rest.exchange("/v1/projects/" + project + "/insight/proposals/" + id + "/patch",
                org.springframework.http.HttpMethod.GET, new HttpEntity<>(admin()), byte[].class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).startsWith("diff --git a/" + LOAN);
        repo.git.apply().setPatch(new ByteArrayInputStream(response.getBody())).call();
        assertThat(Files.readString(repo.directory.resolve(LOAN))).contains("# proposed");
        String merged = repo.commit("Apply proposal", Map.of());

        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        InsightProposalEntity adopted = proposals.findById(id).orElseThrow();
        assertThat(adopted.getStatus()).isEqualTo(InsightProposalEntity.Status.ADOPTED);
        assertThat(adopted.getAdoptedVersion()).isEqualTo(2);
        Version version = versions.versions(project, "loan").getFirst();
        assertThat(version.origin()).isEqualTo(DefinitionVersionService.Origin.INSIGHT);
        assertThat(version.source().commit()).isEqualTo(merged);
    }

    @Test
    void aWrongAddressBranchOrRepositoryIsRefusedAndTheProjectStaysEditable() throws Exception {
        repo.commit("Not a project", Map.of("README.md", "# Something else"));
        assertThatThrownBy(() -> links.link(project, new LinkRequest(repo.url(), "nope", null, null, null, null, null, null)))
                .isInstanceOfSatisfying(ApiException.class, refused -> {
                    assertThat(refused.code()).isEqualTo(ApiErrorCode.GIT_REMOTE_FAILED);
                    assertThat(refused.getMessage()).contains("'nope' does not exist");
                });
        for (String url : List.of("http://git.internal/loans.git", "https://token@git.internal/loans.git",
                "git://git.internal/loans.git", "ext::sh -c id")) {
            assertThatThrownBy(() -> links.link(project, new LinkRequest(url, "main", null, null, null, null, null, null)))
                    .as(url).isInstanceOfSatisfying(ApiException.class, refused ->
                            assertThat(refused.status()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        assertThatThrownBy(() -> links.link(project, new LinkRequest("git@git.internal:loans.git", "main",
                AuthType.SSH_KEY, null, "not a key", null, null, null)))
                .hasMessageContaining("private key");
        assertThat(links.get(project).linked()).isFalse();
        documents.create(project, "loan", "", apl("loan", "studio"));

        // An existing repository that holds no project must not read as "delete everything".
        link(true);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.REFUSED);
        assertThat(links.get(project).error().message()).contains("holds no Abada project");
        assertThat(documentRepository.findByProjectIdAndProcessKey(project, "loan").orElseThrow().getStatus())
                .isEqualTo(ProjectProcessDocumentEntity.Status.ACTIVE);
    }

    @Test
    void onlyAnOwnerLinksAndSecretsNeverComeBack() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        GitLink created = links.link(project, new LinkRequest(repo.url(), "main", AuthType.HTTPS_TOKEN, "bot",
                "glpat-very-secret-1234", null, null, null));
        assertThat(created.webhookSecret()).hasSize(64);
        assertThat(created.secretHint()).isEqualTo("****1234");
        assertThat(jdbc.queryForMap("select * from project_git_links").values().toString())
                .doesNotContain("very-secret", created.webhookSecret());
        assertThat(audits("project.git.link").toString()).doesNotContain("very-secret", created.webhookSecret());
        assertThat(links.get(project).toString() + links.get(project).webhookSecret()).doesNotContain("very-secret");

        // The stored token is kept for the same repository and never follows the project to another one.
        assertThat(links.link(project, new LinkRequest(repo.url(), "main", AuthType.HTTPS_TOKEN, "bot", null, 600,
                null, null)).webhookSecret()).isNull();
        assertThatThrownBy(() -> links.link(project, new LinkRequest(repo.url() + "/", "main", AuthType.HTTPS_TOKEN,
                "bot", null, null, null, null))).hasMessageContaining("access token");

        IdentityContext.set(new Identity(principal("guest").getId(), "guest", List.of()));
        assertThatThrownBy(() -> links.get(project)).hasMessageContaining("not found");
        assertThatThrownBy(() -> links.unlink(project)).hasMessageContaining("not found");
        assertThatThrownBy(() -> links.requestSync(project)).hasMessageContaining("not found");
        assertThatThrownBy(() -> links.rotateWebhookSecret(project)).hasMessageContaining("not found");
        assertThatThrownBy(() -> links.link(project, request(false))).hasMessageContaining("not found");
    }

    @Test
    void aWebhookNeedsTheSecretAndOnlyBringsTheNextCheckForward() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        GitLink link = link(false);
        worker.runOnce("a");
        String path = link.webhookPath().substring("/api".length());
        byte[] body = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        String signature = hmac(link.webhookSecret(), body);

        for (Map<String, String> bad : List.of(Map.<String, String>of(), Map.of("X-Gitlab-Token", "wrong"),
                Map.of("X-Hub-Signature-256", "sha256=" + hmac("wrong", body)), Map.of("X-Gitea-Signature", "zz"))) {
            assertThat(webhook(path, bad, body)).as(bad.toString()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        assertThat(webhook("/v1/git-webhooks/unknown", Map.of("X-Gitlab-Token", link.webhookSecret()), body))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(worker.runOnce("a")).isNull();

        for (Map<String, String> good : List.of(Map.of("X-Gitlab-Token", link.webhookSecret()),
                Map.of("X-Hub-Signature-256", "sha256=" + signature), Map.of("X-Gitea-Signature", signature),
                Map.of("X-Forgejo-Signature", signature))) {
            assertThat(webhook(path, good, body)).as(good.keySet().toString()).isEqualTo(HttpStatus.ACCEPTED);
            assertThat(worker.runOnce("a")).isEqualTo(Outcome.UNCHANGED);
        }
        String rotated = links.rotateWebhookSecret(project).webhookSecret();
        assertThat(webhook(path, Map.of("X-Gitlab-Token", link.webhookSecret()), body))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(webhook(path, Map.of("X-Gitlab-Token", rotated), body)).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void replicasShareTheLinksAndALostLeaseWritesNothing() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        link(false);
        var held = worker.claim(Instant.now(), "a");
        assertThat(worker.runOnce("b")).as("held by the other replica").isNull();

        // A push during the check is not forgotten when the check ends.
        links.requestSync(project);
        assertThat(worker.check(held, "a")).isEqualTo(Outcome.APPLIED);
        assertThat(worker.runOnce("b")).isEqualTo(Outcome.UNCHANGED);

        // Relinked while a replica was reading the previous branch: what it read is dropped.
        makeDue();
        repo.commit("Second", Map.of(LOAN, apl("loan", "loan.v2")));
        var stale = worker.claim(Instant.now(), "a");
        link(false);
        assertThat(worker.check(stale, "a")).isEqualTo(Outcome.LOST);
        assertThat(versions.versions(project, "loan")).hasSize(1);

        // A crashed replica: its lease expires and another one takes the link over.
        assertThat(worker.claim(Instant.now().minus(GitSyncWorker.LEASE).minusSeconds(1), "a")).isNull();
        jdbc.update("update project_git_links set lease_owner = 'dead', lease_expires_at = now() - interval '1 second',"
                + " next_check_at = now() - interval '1 second'");
        assertThat(worker.runOnce("b")).isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "loan")).hasSize(2);

        links.unlink(project);
        assertThat(worker.runOnce("b")).isNull();
    }

    @Test
    void anUnreachableServerIsRetriedLaterAndNamesNoSecret() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        link(false);
        worker.runOnce("a");
        Files.move(repo.directory, temp.resolve("moved"));
        assertThat(sync()).isEqualTo(Outcome.UNREACHABLE);
        GitLink state = links.get(project);
        assertThat(state.status()).isEqualTo(Status.FAILED);
        assertThat(state.error().commit()).isNull();
        Files.move(temp.resolve("moved"), repo.directory);
        makeDue();
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.UNCHANGED);
        assertThat(links.get(project).status()).isEqualTo(Status.SYNCED);
    }

    // ------------------------------------------------------------------ helpers

    private LinkRequest request(boolean replaceExisting) {
        return new LinkRequest(repo.url(), GitFixture.BRANCH, null, null, null, null, replaceExisting, null);
    }

    private GitLink link(boolean replaceExisting) {
        return links.link(project, request(replaceExisting));
    }

    private Outcome sync() {
        links.requestSync(project);
        return worker.runOnce("a");
    }

    private void makeDue() {
        jdbc.update("update project_git_links set next_check_at = now() - interval '1 second'");
    }

    private void refusedAsManaged(org.assertj.core.api.ThrowableAssert.ThrowingCallable edit) {
        assertThatThrownBy(edit).isInstanceOfSatisfying(ApiException.class, refused -> {
            assertThat(refused.code()).isEqualTo(ApiErrorCode.GIT_MANAGED_PROJECT);
            assertThat(refused.status()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(refused.details()).containsEntry("branch", "main");
        });
    }

    private String folder(String projectId, String name) {
        return trees.tree(projectId).stream().filter(node -> node.name().equals(name)).map(ProjectTreeNodeDTO::id)
                .findFirst().orElseThrow();
    }

    private List<String> audits(String action) {
        return jdbc.queryForList("select coalesce(details_json, '') from admin_audit_events where action = ? and"
                + " (project_id = ?) order by id", String.class, action, project);
    }

    private org.springframework.http.ResponseEntity<Map> deployOverHttp() {
        HttpHeaders headers = admin();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        var body = new LinkedMultiValueMap<String, Object>();
        body.add("file", new ByteArrayResource(apl("plain", "plain").getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "plain.apl.yaml"; }
        });
        return rest.postForEntity("/v1/processes/deploy", new HttpEntity<>(body, headers), Map.class);
    }

    private HttpStatus webhook(String path, Map<String, String> headers, byte[] body) {
        HttpHeaders all = new HttpHeaders();
        all.setContentType(MediaType.APPLICATION_JSON);
        headers.forEach(all::set);
        return HttpStatus.valueOf(rest.postForEntity(path, new HttpEntity<>(body, all), String.class).getStatusCode()
                .value());
    }

    private static String hmac(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }

    private static HttpHeaders admin() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User", "root");
        headers.set("X-Groups", "abada-admin");
        return headers;
    }

    private static InsightProposalEntity proposal(ProcessDefinitionEntity definition) {
        InsightProposalEntity proposal = new InsightProposalEntity();
        proposal.setProjectId(definition.getProjectId());
        proposal.setDefinitionKey(definition.getProcessKey());
        proposal.setDefinitionDeploymentId(definition.getDeploymentId());
        proposal.setTargetVersion(definition.getVersion());
        proposal.setTargetChecksum(definition.getChecksum());
        proposal.setTargetSource(definition.getBpmnXml());
        proposal.setProposedSource("# proposed\n" + definition.getBpmnXml());
        proposal.setRationale("test");
        proposal.setRequiredGroups("lane:TECHNICAL");
        proposal.setRequiredApprovals(1);
        proposal.setApprovalMode(InsightProposalEntity.ApprovalMode.PARALLEL);
        proposal.setStatus(InsightProposalEntity.Status.DRAFT);
        proposal.setCreatedAt(Instant.now());
        proposal.setUpdatedAt(Instant.now());
        return proposal;
    }

    private void signInAsOwner() {
        IdentityContext.set(new Identity(principal("owner").getId(), "owner", List.of()));
    }

    private PrincipalEntity principal(String username) {
        PrincipalEntity principal = new PrincipalEntity();
        principal.setIssuer("test");
        principal.setSubjectId(username + "-subject");
        principal.setUsername(username);
        principal.setFirstSeenAt(Instant.now());
        principal.setLastSeenAt(Instant.now());
        return principals.save(principal);
    }
}
