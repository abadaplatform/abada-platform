package com.abada.engine.git;

import static com.abada.engine.git.GitFixture.apl;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.core.versioning.DefinitionVersionService;
import com.abada.engine.git.GitLinkService.GitLink;
import com.abada.engine.git.GitLinkService.LinkRequest;
import com.abada.engine.git.GitLinkService.ResolveRequest;
import com.abada.engine.git.GitLinkService.Side;
import com.abada.engine.git.GitLinkService.Status;
import com.abada.engine.git.GitSyncWorker.Outcome;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.AuthType;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.ErrorKind;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.Mode;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.project.ProjectDocumentService;
import com.abada.engine.project.ProjectService;
import com.abada.engine.project.ProjectTreeService;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Git sync G4 on PostgreSQL: what is changed in Studio becomes commits of the linked branch. */
@Testcontainers
@SpringBootTest(classes = AbadaEngineApplication.class,
        properties = { "abada.git.sync.enabled=false", "abada.git.allowed-schemes=file,https,ssh" })
@ActiveProfiles("test")
class PostgresTwoWayGitSyncTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("abada_git2").withUsername("abada").withPassword("abada");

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
    @Autowired GitRemoteClient remotes;
    @Autowired ProjectService projects;
    @Autowired ProjectDocumentService documents;
    @Autowired ProjectTreeService trees;
    @Autowired ProjectArchiveService archives;
    @Autowired ProjectProcessDocumentRepository documentRepository;
    @Autowired DefinitionVersionService versions;
    @Autowired PrincipalRepository principals;
    @Autowired DatabaseTestHelper database;
    @Autowired JdbcTemplate jdbc;

    @TempDir Path temp;
    private GitFixture repo;
    private String project;
    private Identity owner;

    @BeforeEach
    void setUp() throws Exception {
        database.cleanup();
        owner = new Identity(principal("owner").getId(), "owner", List.of());
        IdentityContext.set(owner);
        repo = new GitFixture(Files.createDirectory(temp.resolve("loans")));
        project = projects.create("loans", "Loans", "").getId();
    }

    @AfterEach
    void tearDown() {
        repo.close();
        IdentityContext.clear();
    }

    @Test
    void editsBecomeOneCommitOnceNobodyEditsAndAreDeployedOnlyByAPerson() throws Exception {
        String first = repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), "README.md", "# Loans",
                "src/Main.java", "class Main {}"));
        link(Mode.TWO_WAY);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        assertThat(links.get(project).pending()).isNull();

        edit("loan", "loan.v2");
        PrincipalEntity bob = principal("bob");
        projects.putMember(project, bob.getId(), null, java.util.Set.of(Role.MAINTAINER), java.util.Set.of(),
                java.util.Set.of());
        IdentityContext.set(new Identity(bob.getId(), "bob", List.of()));
        edit("loan", "loan.v3");
        IdentityContext.set(owner);
        GitLink waiting = links.get(project);
        assertThat(waiting.pending().editors()).containsExactly("bob", "owner");
        assertThat(waiting.pending().commitAt()).isAfter(Instant.now());
        assertThat(worker.runOnce("a")).as("people are still editing").isNull();

        nobodyEditsForAWhile();
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        RevCommit commit = repo.pull();
        assertThat(commit.getParent(0).getName()).isEqualTo(first);
        assertThat(commit.getShortMessage()).isEqualTo("Update " + LOAN);
        assertThat(commit.getAuthorIdent().getName()).isEqualTo("bob");
        assertThat(commit.getAuthorIdent().getEmailAddress()).isEqualTo("bob@abada.invalid");
        assertThat(commit.getFullMessage()).endsWith("\n\nCo-authored-by: owner <owner@abada.invalid>\n");
        assertThat(repo.read(LOAN)).isEqualTo(apl("loan", "loan.v3"));
        assertThat(repo.read("README.md")).isEqualTo("# Loans");
        assertThat(repo.read("src/Main.java")).isEqualTo("class Main {}");
        assertThat(links.get(project)).satisfies(state -> {
            assertThat(state.status()).isEqualTo(Status.SYNCED);
            assertThat(state.commit()).isEqualTo(commit.getName());
            assertThat(state.pending()).isNull();
        });
        assertThat(audits("project.git.push")).singleElement().asString().contains(LOAN, "bob");

        assertThat(sync()).as("our own commit is not new").isEqualTo(Outcome.UNCHANGED);
        assertThat(versions.versions(project, "loan")).as("a commit does not deploy").hasSize(1);
        ProjectProcessDocumentEntity document = document("loan");
        documents.deploy(project, document.getId(), document.getEntityVersion());
        assertThat(sync()).isEqualTo(Outcome.UNCHANGED);
        assertThat(versions.versions(project, "loan").getFirst()).satisfies(version -> {
            assertThat(version.deployedBy()).isEqualTo("owner");
            assertThat(version.source().commit()).isEqualTo(commit.getName());
        });
        assertThat(links.get(project).drift()).isEmpty();
    }

    @Test
    void aPushAndAnEditOfDifferentFilesAreBothKeptAndOnlyThePushIsDeployed() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), TRIAGE, apl("triage", "triage.v1")));
        link(Mode.TWO_WAY);
        worker.runOnce("a");

        edit("loan", "loan.studio");
        String pushed = repo.commit("Triage", Map.of(TRIAGE, apl("triage", "triage.git")));
        makeDue();
        assertThat(worker.runOnce("a")).as("the push does not wait for the edit").isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "triage").getFirst().source().commit()).isEqualTo(pushed);
        assertThat(document("loan").getAplSource()).contains("loan.studio");
        assertThat(links.get(project).pending()).isNotNull();

        nobodyEditsForAWhile();
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(repo.pull().getParent(0).getName()).isEqualTo(pushed);
        assertThat(repo.read(LOAN)).contains("loan.studio");
        assertThat(repo.read(TRIAGE)).contains("triage.git");
        assertThat(versions.versions(project, "loan")).as("still waits for a person").hasSize(1);

        repo.commit("Documentation", Map.of("README.md", "changed"));
        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "loan")).as("also after another push").hasSize(1);
    }

    @Test
    void aFileChangedOnBothSidesStopsTheSynchronisationUntilAPersonChooses() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), TRIAGE, apl("triage", "triage.v1")));
        link(Mode.TWO_WAY);
        worker.runOnce("a");
        edit("loan", "loan.studio");
        edit("triage", "triage.studio");
        String theirs = repo.commit("Both", Map.of(LOAN, apl("loan", "loan.git"), TRIAGE, apl("triage", "triage.git")));

        assertThat(sync()).isEqualTo(Outcome.CONFLICT);
        assertThat(links.get(project)).satisfies(state -> {
            assertThat(state.status()).isEqualTo(Status.CONFLICT);
            assertThat(state.conflicts()).containsExactly(LOAN, TRIAGE);
            assertThat(state.error().commit()).isEqualTo(theirs);
        });
        assertThat(repo.pull().getName()).as("nothing sent").isEqualTo(theirs);
        assertThat(document("loan").getAplSource()).contains("loan.studio");
        assertThat(versions.versions(project, "loan")).hasSize(1);

        assertThatThrownBy(() -> links.resolve(project, new ResolveRequest(Map.of(LOAN, Side.STUDIO))))
                .isInstanceOf(ApiException.class).hasMessageContaining(TRIAGE);
        links.resolve(project, new ResolveRequest(Map.of(LOAN, Side.STUDIO, TRIAGE, Side.GIT)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(repo.pull().getParent(0).getName()).isEqualTo(theirs);
        assertThat(repo.read(LOAN)).contains("loan.studio");
        assertThat(repo.read(TRIAGE)).contains("triage.git");
        assertThat(document("loan").getAplSource()).contains("loan.studio");
        assertThat(document("triage").getAplSource()).contains("triage.git");
        assertThat(links.get(project).status()).isEqualTo(Status.SYNCED);
        assertThat(links.get(project).conflicts()).isEmpty();
        assertThatThrownBy(() -> links.resolve(project, new ResolveRequest(Map.of(LOAN, Side.GIT))))
                .isInstanceOf(ApiException.class).hasMessageContaining("no conflict");
    }

    @Test
    void createdRenamedMovedAndRemovedFilesFollowInBothDirections() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1"), "resources/old.txt", "old",
                "resources/keep.txt", "keep"));
        link(Mode.TWO_WAY);
        worker.runOnce("a");

        ProjectProcessDocumentEntity loan = document("loan");
        documents.rename(project, loan.getId(), loan.getEntityVersion(), "credit.apl.yaml");
        documents.create(project, "triage", "Sorts requests", apl("triage", "triage.v1"), node("processes"), "triage.apl.yaml");
        trees.deleteResource(project, node("old.txt"));
        String empty = trees.createFolder(project, node("resources"), "letters").getId();
        trees.createResource(project, node("agents"), "crm", "application/json",
                ProjectResourceEntity.Kind.RESOURCE, "{}".getBytes(StandardCharsets.UTF_8));
        assertThat(sync()).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.holds(LOAN)).isFalse();
        assertThat(repo.holds("resources/old.txt")).isFalse();
        assertThat(repo.read("processes/credit.apl.yaml")).contains("loan.v1");
        assertThat(repo.read("resources/keep.txt")).isEqualTo("keep");
        assertThat(repo.read("agents/crm")).isEqualTo("{}");
        assertThat(repo.read("abada.project.yaml")).contains("Sorts requests", "resources/letters");
        assertThat(sync()).isEqualTo(Outcome.UNCHANGED);

        // The other way, with an edit and an empty folder of Studio still waiting.
        documents.save(project, document("triage").getId(), document("triage").getEntityVersion(), "Sorts all requests",
                apl("triage", "triage.v1"));
        trees.createFolder(project, node("resources"), "drafts");
        repo.commit("Remove", files("resources/keep.txt", null));
        assertThat(sync()).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.read("abada.project.yaml")).contains("Sorts all requests", "resources/letters", "resources/drafts")
                .doesNotContain("keep.txt");
        assertThat(archives.export(project, false).files()).doesNotContainKey("resources/keep.txt");
        assertThat(document("triage").getDescription()).isEqualTo("Sorts all requests");
        trees.deleteFolder(project, empty);
        assertThat(sync()).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.read("abada.project.yaml")).doesNotContain("resources/letters");
    }

    @Test
    void aStudioProjectFillsANewRepositoryAndFilesOfEachSideAreKept() throws Exception {
        repo.commit("Initial commit", Map.of("README.md", "# New"));
        documents.create(project, "loan", "", apl("loan", "loan.studio"), node("processes"), "loan.apl.yaml");
        link(Mode.TWO_WAY);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.read(LOAN)).contains("loan.studio");
        assertThat(repo.read("README.md")).isEqualTo("# New");
        assertThatThrownBy(() -> versions.versions(project, "loan")).as("not deployed").isInstanceOf(ApiException.class);

        // Another project meets a branch that already holds the same process with another content.
        String other = projects.create("other", "Other", "").getId();
        project = other;
        documents.create(other, "loan", "", apl("loan", "loan.other"), node("processes"), "loan.apl.yaml");
        documents.create(other, "triage", "", apl("triage", "triage.other"), node("processes"), "triage.apl.yaml");
        link(Mode.TWO_WAY);
        assertThat(sync()).isEqualTo(Outcome.CONFLICT);
        assertThat(links.get(other).conflicts()).containsExactly(LOAN);
        links.resolve(other, new ResolveRequest(Map.of(LOAN, Side.GIT)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.read(LOAN)).contains("loan.studio");
        assertThat(repo.read(TRIAGE)).contains("triage.other");
        assertThat(document("loan").getAplSource()).contains("loan.studio");
    }

    @Test
    void linkingAnEmptyRepositoryCreatesTheBranchThenSendsTheProject() throws Exception {
        documents.create(project, "loan", "", apl("loan", "loan.studio"), node("processes"), "loan.apl.yaml");
        assertThatThrownBy(() -> link(Mode.READ_ONLY)).isInstanceOf(ApiException.class)
                .hasMessageContaining("repository is empty");
        assertThat(repo.git.branchList().call()).as("a read-only link never writes").isEmpty();

        // There is nothing in the branch to take instead of Studio's files.
        links.link(project, new LinkRequest(repo.url(), GitFixture.BRANCH, AuthType.HTTPS_TOKEN, null, "token",
                null, true, Mode.TWO_WAY));
        RevCommit first = repo.pull();
        assertThat(first.getParentCount()).isZero();
        assertThat(first.getShortMessage()).isEqualTo("Initial commit");
        assertThat(first.getAuthorIdent().getEmailAddress()).isEqualTo("owner@abada.invalid");
        assertThat(audits("project.git.link")).singleElement().asString().contains("branchCreated");

        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(repo.pull().getParent(0).getName()).isEqualTo(first.getName());
        assertThat(repo.read(LOAN)).contains("loan.studio");
        assertThat(links.get(project).status()).isEqualTo(Status.SYNCED);
    }

    @Test
    void aMissingBranchIsNotCreatedInARepositoryThatHoldsAnother() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        assertThatThrownBy(() -> links.link(project, new LinkRequest(repo.url(), "mian", AuthType.HTTPS_TOKEN, null,
                "token", null, null, Mode.TWO_WAY))).isInstanceOf(ApiException.class)
                .hasMessageContaining("'mian' does not exist");
        assertThat(repo.git.branchList().call()).hasSize(1);
        assertThat(links.get(project).linked()).isFalse();
    }

    @Test
    void linkingAgainARepositoryThatWasRecreatedEmptyKeepsTheFilesOfStudio() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        link(Mode.TWO_WAY);
        worker.runOnce("a");
        repo.close();
        org.springframework.util.FileSystemUtils.deleteRecursively(repo.directory);
        repo = new GitFixture(Files.createDirectory(repo.directory));

        assertThat(sync()).as("a branch that disappears is not created behind people's back")
                .isEqualTo(Outcome.UNREACHABLE);
        assertThat(repo.git.branchList().call()).isEmpty();
        link(Mode.TWO_WAY);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.read(LOAN)).contains("loan.v1");
        assertThat(document("loan").getAplSource()).contains("loan.v1");
    }

    @Test
    void aCommitSentButNotRecordedIsRecognisedAndARaceIsNeverForced() throws Exception {
        String first = repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        link(Mode.TWO_WAY);
        worker.runOnce("a");
        edit("loan", "loan.v2");
        GitRemoteClient.Remote remote = new GitRemoteClient.Remote(repo.url(), "main", AuthType.HTTPS_TOKEN, null,
                "token", null);
        Map<String, byte[]> writes = Map.of(LOAN, apl("loan", "loan.v2").getBytes(StandardCharsets.UTF_8));
        // As if the engine stopped between the push and its record.
        String sent = remotes.push(remote, first, writes, "Update", List.of("owner"));
        assertThat(sync()).isEqualTo(Outcome.APPLIED);
        assertThat(links.get(project)).satisfies(state -> {
            assertThat(state.status()).isEqualTo(Status.SYNCED);
            assertThat(state.commit()).isEqualTo(sent);
            assertThat(state.pending()).isNull();
        });
        assertThat(versions.versions(project, "loan")).as("still our own change").hasSize(1);
        assertThat(repo.pull().getName()).as("nothing sent twice").isEqualTo(sent);

        assertThatThrownBy(() -> remotes.push(remote, first, writes, "Late", List.of("owner")))
                .isInstanceOf(GitPushMovedException.class);
    }

    @Test
    void anEditCanRepairACommitThatWasRefused() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        link(Mode.TWO_WAY);
        worker.runOnce("a");
        repo.commit("Bad", Map.of(LOAN, apl("loan", "loan.bad").replace("next: end", "next: nowhere")));
        assertThat(sync()).isEqualTo(Outcome.REFUSED);
        assertThat(links.get(project).error().kind()).isEqualTo(ErrorKind.REFUSED);

        edit("loan", "loan.fixed");
        makeDue();
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.CONFLICT);
        links.resolve(project, new ResolveRequest(Map.of(LOAN, Side.STUDIO)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        repo.pull();
        assertThat(repo.read(LOAN)).contains("loan.fixed");
    }

    @Test
    void theModeIsExplicitNeedsACredentialAndNeverDropsWaitingEdits() throws Exception {
        repo.commit("First", Map.of(LOAN, apl("loan", "loan.v1")));
        assertThatThrownBy(() -> links.link(project, new LinkRequest(repo.url(), "main", AuthType.NONE, null, null,
                null, null, Mode.TWO_WAY))).isInstanceOf(ApiException.class).hasMessageContaining("may write");
        assertThat(link(null).mode()).as("read-only unless asked").isEqualTo(Mode.READ_ONLY);
        worker.runOnce("a");
        assertThatThrownBy(() -> edit("loan", "loan.v2")).isInstanceOfSatisfying(ApiException.class, refused ->
                assertThat(refused.code()).isEqualTo(ApiErrorCode.GIT_MANAGED_PROJECT));

        link(Mode.TWO_WAY);
        assertThat(sync()).isEqualTo(Outcome.UNCHANGED);
        edit("loan", "loan.v2");
        assertThatThrownBy(() -> link(Mode.READ_ONLY)).isInstanceOf(ApiException.class)
                .hasMessageContaining("Synchronize first");
        assertThat(sync()).isEqualTo(Outcome.SENT);
        assertThat(link(Mode.READ_ONLY).mode()).isEqualTo(Mode.READ_ONLY);
    }

    private GitLink link(Mode mode) {
        return links.link(project, new LinkRequest(repo.url(), GitFixture.BRANCH, AuthType.HTTPS_TOKEN, null, "token",
                null, null, mode));
    }

    private void edit(String key, String topic) {
        ProjectProcessDocumentEntity document = document(key);
        documents.save(project, document.getId(), document.getEntityVersion(), document.getDescription(), apl(key, topic));
    }

    private ProjectProcessDocumentEntity document(String key) {
        return documentRepository.findByProjectIdAndProcessKey(project, key).orElseThrow();
    }

    private Outcome sync() {
        links.requestSync(project);
        return worker.runOnce("a");
    }

    private void makeDue() {
        jdbc.update("update project_git_links set next_check_at = now() - interval '1 second'");
    }

    private void nobodyEditsForAWhile() {
        jdbc.update("update project_git_links set edited_at = now() - interval '40 seconds',"
                + " first_edited_at = now() - interval '40 seconds'");
        makeDue();
    }

    private static Map<String, String> files(String path, String content) {
        Map<String, String> files = new java.util.HashMap<>();
        files.put(path, content);
        return files;
    }

    private String node(String name) {
        return jdbc.queryForObject("select id from project_folders where project_id = ? and name = ? union all "
                + "select id from project_resources where project_id = ? and name = ?", String.class, project, name,
                project, name);
    }

    private List<String> audits(String action) {
        return jdbc.queryForList("select coalesce(details_json, '') from admin_audit_events where action = ? and"
                + " (project_id = ?) order by id", String.class, action, project);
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
