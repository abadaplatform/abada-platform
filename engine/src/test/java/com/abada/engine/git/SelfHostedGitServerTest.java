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
import com.abada.engine.git.GitLinkService.Status;
import com.abada.engine.git.GitSyncWorker.Outcome;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.AuthType;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.ErrorKind;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.Mode;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.project.ProjectDocumentService;
import com.abada.engine.project.ProjectService;
import com.abada.engine.project.ProjectConstants;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Git sync G3 against a real self-hosted Git server: private repository, token, deploy key and webhook. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, classes = AbadaEngineApplication.class,
        properties = { "abada.git.sync.enabled=false", "abada.git.allowed-schemes=http,https,ssh",
                "abada.git.allowed-hosts=localhost" })
@ActiveProfiles("test")
class SelfHostedGitServerTest {
    private static final String LOAN = "processes/loan.apl.yaml";
    private static final String PASSWORD = "local-test-only-1";

    @Container
    private static final GenericContainer<?> GITEA = new GenericContainer<>("gitea/gitea:1.24")
            .withEnv("GITEA__security__INSTALL_LOCK", "true")
            .withEnv("GITEA__webhook__ALLOWED_HOST_LIST", "*")
            .withExtraHost("engine.internal", "host-gateway")
            .withExposedPorts(3000, 22)
            .waitingFor(Wait.forHttp("/api/healthz").forPort(3000).withStartupTimeout(Duration.ofMinutes(2)));

    private static String token;

    @Autowired GitLinkService links;
    @Autowired GitSyncWorker worker;
    @Autowired DefinitionVersionService versions;
    @Autowired ProjectDocumentService documents;
    @Autowired ProjectService projects;
    @Autowired PrincipalRepository principals;
    @Autowired ProjectProcessDocumentRepository documentRepository;
    @Autowired DatabaseTestHelper database;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;
    @TempDir Path temp;

    private String project = ProjectConstants.DEFAULT_PROJECT_ID;
    private GitFixture repo;
    private String name;

    @BeforeEach
    void setUp() throws Exception {
        database.cleanup();
        IdentityContext.set(new Identity(null, "root", List.of("abada-admin")));
        if (token == null) {
            var created = GITEA.execInContainer("su", "git", "-c", "gitea admin user create --admin --username dev"
                    + " --password " + PASSWORD + " --email dev@example.test --must-change-password=false");
            assertThat(created.getExitCode()).as(created.getStderr()).isZero();
            token = api("POST", "/users/dev/tokens", "{\"name\":\"t\",\"scopes\":[\"all\"]}").get("sha1").asText();
        }
        name = "loans-" + System.nanoTime();
        api("POST", "/user/repos", "{\"name\":\"" + name + "\",\"private\":true}");
        repo = new GitFixture(Files.createDirectory(temp.resolve("work")));
    }

    @AfterEach
    void tearDown() {
        repo.close();
        IdentityContext.clear();
    }

    @Test
    void aPushToAPrivateRepositoryIsDeployedThroughItsSignedWebhook() throws Exception {
        String first = push("First", "loan.v1");
        assertThatThrownBy(() -> links.link(project, https(AuthType.NONE, null)))
                .satisfies(SelfHostedGitServerTest::refusedByTheServer);
        assertThatThrownBy(() -> links.link(project, https(AuthType.HTTPS_TOKEN, "wrong-token")))
                .satisfies(SelfHostedGitServerTest::refusedByTheServer).hasMessageNotContaining("wrong-token");

        GitLink link = links.link(project, https(AuthType.HTTPS_TOKEN, token));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "loan").getFirst().source().commit()).isEqualTo(first);

        api("POST", "/repos/dev/" + name + "/hooks", json.writeValueAsString(Map.of("type", "gitea", "active", true,
                "events", List.of("push"), "config", Map.of("content_type", "json", "secret", link.webhookSecret(),
                        "url", "http://engine.internal:" + port + link.webhookPath()))));
        String second = push("Second", "loan.v2");
        // Not due for minutes: only the server's signed call can make this link due.
        Outcome outcome = null;
        for (int i = 0; i < 100 && outcome == null; i++) {
            outcome = worker.runOnce("a");
            if (outcome == null) Thread.sleep(100);
        }
        assertThat(outcome).isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "loan").getFirst().source().commit()).isEqualTo(second);
    }

    @Test
    void aReadOnlyDeployKeyWorksOverSshAndAnotherServerKeyIsRefused() throws Exception {
        String first = push("First", "loan.v1");
        String url = "ssh://git@localhost:" + GITEA.getMappedPort(22) + "/dev/" + name + ".git";
        String key = deployKey("deploy", true);
        String stranger = deployKey("stranger", false);
        assertThatThrownBy(() -> links.link(project, ssh(url, stranger))).satisfies(SelfHostedGitServerTest::refusedByTheServer);

        GitLink link = links.link(project, ssh(url, key));
        assertThat(link.hostKeyFingerprint()).startsWith("SHA256:");
        assertThat(GITEA.execInContainer("sh", "-c", "for f in /data/ssh/ssh_host_*.pub; do ssh-keygen -lf $f; done")
                .getStdout()).contains(link.hostKeyFingerprint());
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        assertThat(links.get(project).commit()).isEqualTo(first);

        push("Second", "loan.v2");
        String other = GITEA.execInContainer("cat", "/tmp/stranger.pub").getStdout().strip();
        jdbc.update("update project_git_links set ssh_host_key = ?", other.substring(0, other.lastIndexOf(' ')));
        links.requestSync(project);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.UNREACHABLE);
        assertThat(links.get(project).status()).isEqualTo(Status.FAILED);
        assertThat(links.get(project).error().message()).contains("SSH key of the Git server changed");
        assertThat(versions.versions(project, "loan")).hasSize(1);

        // Saving the key again is how an owner accepts the new server key.
        links.link(project, ssh(url, key));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        assertThat(versions.versions(project, "loan")).hasSize(2);
    }

    @Test
    void studioChangesArePushedWithATokenAndAProtectedBranchKeepsThemWaiting() throws Exception {
        push("First", "loan.v1");
        push("Second", "loan.v2");
        studioProject();
        String reader = api("POST", "/users/dev/tokens", json.writeValueAsString(Map.of("name", "r-" + name,
                "scopes", List.of("read:repository")))).get("sha1").asText();
        assertThatThrownBy(() -> links.link(project, twoWay(https(AuthType.HTTPS_TOKEN, reader))))
                .satisfies(SelfHostedGitServerTest::refusedByTheServer).hasMessageNotContaining(reader);

        links.link(project, twoWay(https(AuthType.HTTPS_TOKEN, token)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        edit("loan.v3");
        links.requestSync(project);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(git("log -1 --format=%H,%an,%s main")).isEqualTo(links.get(project).commit() + ",owner,Update " + LOAN);
        assertThat(git("rev-list --count main")).as("the shallow fetch leaves the history whole").isEqualTo("3");
        assertThat(onTheServer()).contains("loan.v3");

        api("POST", "/repos/dev/" + name + "/branch_protections",
                "{\"rule_name\":\"main\",\"branch_name\":\"main\",\"enable_push\":false}");
        edit("loan.v4");
        links.requestSync(project);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.UNREACHABLE);
        GitLink refused = links.get(project);
        assertThat(refused.error().kind()).isEqualTo(ErrorKind.PUSH);
        assertThat(refused.error().message()).doesNotContain(token);
        assertThat(refused.pending()).isNotNull();
        assertThat(onTheServer()).contains("loan.v3");

        api("DELETE", "/repos/dev/" + name + "/branch_protections/main", null);
        links.requestSync(project);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(links.get(project).pending()).isNull();
        assertThat(links.get(project).error()).isNull();
        assertThat(onTheServer()).contains("loan.v4");
    }

    @Test
    void studioChangesArePushedOverSshWithAKeyThatMayWrite() throws Exception {
        push("First", "loan.v1");
        String url = "ssh://git@localhost:" + GITEA.getMappedPort(22) + "/dev/" + name + ".git";
        studioProject();
        String reader = deployKey("reader-" + name, true);
        String writer = deployKey("writer-" + name, false);
        register("writer-" + name, false);
        assertThatThrownBy(() -> links.link(project, twoWay(ssh(url, reader))))
                .satisfies(SelfHostedGitServerTest::refusedByTheServer);
        links.link(project, twoWay(ssh(url, writer)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.APPLIED);
        edit("loan.v2");
        links.requestSync(project);
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(onTheServer()).contains("loan.v2");
    }

    @Test
    void anEmptyRepositoryGetsItsBranchOverHttpAndSsh() throws Exception {
        studioProject();
        String processes = jdbc.queryForObject("select id from project_folders where project_id = ? and name = ?",
                String.class, project, "processes");
        documents.create(project, "loan", "", apl("loan", "loan.v1"), processes, "loan.apl.yaml");
        assertThatThrownBy(() -> links.link(project, https(AuthType.HTTPS_TOKEN, token)))
                .satisfies(SelfHostedGitServerTest::refusedByTheServer).hasMessageContaining("repository is empty");
        links.link(project, twoWay(https(AuthType.HTTPS_TOKEN, token)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(git("log --format=%s main")).isEqualTo("Update " + LOAN + "\nInitial commit");
        assertThat(onTheServer()).contains("loan.v1");

        name = "empty-" + name;
        api("POST", "/user/repos", "{\"name\":\"" + name + "\",\"private\":true}");
        String writer = deployKey("empty-" + name, false);
        register("empty-" + name, false);
        links.link(project, twoWay(ssh("ssh://git@localhost:" + GITEA.getMappedPort(22) + "/dev/" + name + ".git",
                writer)));
        assertThat(worker.runOnce("a")).isEqualTo(Outcome.SENT);
        assertThat(onTheServer()).contains("loan.v1");
    }

    private static LinkRequest twoWay(LinkRequest request) {
        return new LinkRequest(request.repository(), request.branch(), request.authType(), request.username(),
                request.secret(), request.pollIntervalSeconds(), request.replaceExisting(), Mode.TWO_WAY);
    }

    private void edit(String topic) {
        ProjectProcessDocumentEntity document = documentRepository.findByProjectIdOrderByProcessKeyAsc(project).getFirst();
        documents.save(project, document.getId(), document.getEntityVersion(), document.getDescription(),
                apl("loan", topic));
    }

    /** A project with its folders, as people create it; the default one lost them to the cleanup of the test database. */
    private void studioProject() {
        PrincipalEntity owner = new PrincipalEntity();
        owner.setIssuer("test");
        owner.setSubjectId("owner-subject");
        owner.setUsername("owner");
        owner.setFirstSeenAt(Instant.now());
        owner.setLastSeenAt(Instant.now());
        principals.save(owner);
        IdentityContext.set(new Identity(owner.getId(), "owner", List.of()));
        project = projects.create(name, "Loans", "").getId();
    }

    private String onTheServer() throws Exception {
        return git("show main:" + LOAN);
    }

    private String git(String command) throws Exception {
        var run = GITEA.execInContainer("su", "git", "-c", "git -C /data/git/repositories/dev/" + name + ".git " + command);
        assertThat(run.getExitCode()).as(run.getStderr()).isZero();
        return run.getStdout().strip();
    }

    private static void refusedByTheServer(Throwable refused) {
        assertThat(refused).isInstanceOfSatisfying(ApiException.class, exception ->
                assertThat(exception.code()).isEqualTo(ApiErrorCode.GIT_REMOTE_FAILED));
    }

    private String deployKey(String file, boolean register) throws Exception {
        var made = GITEA.execInContainer("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", file, "-f",
                "/tmp/" + file);
        assertThat(made.getExitCode()).as(made.getStderr()).isZero();
        if (register) register(file, true);
        return GITEA.execInContainer("cat", "/tmp/" + file).getStdout();
    }

    private void register(String file, boolean readOnly) throws Exception {
        api("POST", "/repos/dev/" + name + "/keys", json.writeValueAsString(Map.of("title", file, "read_only",
                readOnly, "key", GITEA.execInContainer("cat", "/tmp/" + file + ".pub").getStdout().strip())));
    }

    private LinkRequest https(AuthType type, String secret) {
        return new LinkRequest(httpUrl(), "main", type, null, secret, null, null, null);
    }

    private static LinkRequest ssh(String url, String key) {
        return new LinkRequest(url, "main", AuthType.SSH_KEY, null, key, null, null, null);
    }

    private String httpUrl() {
        return "http://localhost:" + GITEA.getMappedPort(3000) + "/dev/" + name + ".git";
    }

    private String push(String message, String topic) throws Exception {
        String commit = repo.commit(message, Map.of(LOAN, apl("loan", topic)));
        repo.git.push().setRemote(httpUrl()).setRefSpecs(new RefSpec("refs/heads/main:refs/heads/main"))
                .setCredentialsProvider(new UsernamePasswordCredentialsProvider("dev", token)).call();
        return commit;
    }

    private JsonNode api(String method, String path, String body) throws Exception {
        String basic = Base64.getEncoder().encodeToString(("dev:" + PASSWORD).getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + GITEA.getMappedPort(3000) + "/api/v1" + path))
                .header("Authorization", "Basic " + basic).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(path + " " + response.body()).isBetween(200, 299);
        return response.body().isEmpty() ? null : new ObjectMapper().readTree(response.body());
    }
}
