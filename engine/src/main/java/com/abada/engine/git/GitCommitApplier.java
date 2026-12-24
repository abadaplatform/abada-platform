package com.abada.engine.git;

import com.abada.engine.api.ApiErrorCode;
import com.abada.engine.api.ApiException;
import com.abada.engine.audit.AdminAuditActions;
import com.abada.engine.audit.AdminAuditDetails;
import com.abada.engine.audit.AdminAuditRecorder;
import com.abada.engine.bpmn.compatibility.BpmnParseOptions;
import com.abada.engine.bpmn.compatibility.BpmnValidationException;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.versioning.DeploymentSource;
import com.abada.engine.git.GitSyncState.Conflict;
import com.abada.engine.persistence.entity.InsightProposalEntity;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.Mode;
import com.abada.engine.persistence.entity.ProjectProcessDocumentEntity;
import com.abada.engine.persistence.repository.InsightProposalRepository;
import com.abada.engine.persistence.repository.ProcessDefinitionRepository;
import com.abada.engine.persistence.repository.ProjectGitLinkRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.persistence.repository.ProjectRepository;
import com.abada.engine.project.ProjectAccessService;
import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.project.ProjectArchiveService.ProjectState;
import com.abada.engine.project.ProjectDocumentService;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies one commit of the linked branch to its project (G3): the project's
 * files become those of the commit and every process is deployed with its SHA,
 * in one transaction. If anything is refused, nothing changes and the versions
 * already deployed keep running.
 */
@Service
public class GitCommitApplier {
    /** The link changed, was removed, or another replica took it over; whatever was read is dropped. */
    public static class LeaseLostException extends RuntimeException {
        public LeaseLostException() {
            super("The Git link is no longer held by this check");
        }
    }

    /** Processes with a new version, and rolled-back ones the commit did not change. */
    public record Applied(List<String> deployed, List<String> keptRolledBack) {}

    private final ProjectGitLinkRepository links;
    private final ProjectRepository projects;
    private final ProjectProcessDocumentRepository documents;
    private final ProcessDefinitionRepository definitions;
    private final InsightProposalRepository proposals;
    private final ProjectAccessService access;
    private final ProjectArchiveService archives;
    private final ProjectDocumentService documentService;
    private final AbadaEngine engine;
    private final AdminAuditRecorder audit;

    public GitCommitApplier(ProjectGitLinkRepository links, ProjectRepository projects,
            ProjectProcessDocumentRepository documents, ProcessDefinitionRepository definitions,
            InsightProposalRepository proposals, ProjectAccessService access, ProjectArchiveService archives,
            ProjectDocumentService documentService, AbadaEngine engine, AdminAuditRecorder audit) {
        this.links = links;
        this.projects = projects;
        this.documents = documents;
        this.definitions = definitions;
        this.proposals = proposals;
        this.access = access;
        this.archives = archives;
        this.documentService = documentService;
        this.engine = engine;
        this.audit = audit;
    }

    @Transactional
    public Applied apply(String projectId, String leaseOwner, GitRemoteClient.Checkout checkout) {
        // Same order as linking: the project row first. It also keeps rollbacks out while a commit is applied.
        projects.findByIdForUpdate(projectId).orElseThrow(LeaseLostException::new);
        ProjectGitLinkEntity link = links.findForUpdate(projectId)
                .filter(row -> leaseOwner.equals(row.getLeaseOwner())).orElseThrow(LeaseLostException::new);
        // A project with files of its own may start an empty repository when Studio sends its changes.
        if (link.getMode() == Mode.READ_ONLY || link.isReplaceExisting()) requireProject(checkout);
        return access.asGitSync(projectId, () -> apply(link, checkout));
    }

    private Applied apply(ProjectGitLinkEntity link, GitRemoteClient.Checkout checkout) {
        String projectId = link.getProjectId();
        boolean first = link.getLastCommit() == null;
        GitSyncState state = GitSyncState.parse(link.getSyncState());
        boolean twoWay = link.getMode() == Mode.TWO_WAY && !(first && link.isReplaceExisting());
        Merge merge = twoWay ? merge(projectId, state, checkout) : null;
        if (twoWay) archives.mirrorFiles(projectId, merge.files(), merge.folders(), false);
        else archives.mirrorFiles(projectId, checkout.files(), checkout.folders(), first && !link.isReplaceExisting());
        ProjectState now = archives.state(projectId);

        DeploymentSource source = DeploymentSource.of(link.getRepository(), link.getBranch(), checkout.commit());
        List<String> deployed = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        for (ProjectProcessDocumentEntity document : inCallOrder(projectId)) {
            ProcessDefinitionEntity before = definitions.findFirstByProjectIdAndProcessKeyOrderByVersionDesc(projectId,
                    document.getProcessKey()).orElse(null);
            if (!first && isRolledBack(document, before)) {
                kept.add(document.getProcessKey());
                continue;
            }
            // A change made in Studio is deployed by a person, never as a side effect of somebody else's push.
            if (twoWay && !merge.fromGit().contains(now.processPaths().get(document.getProcessKey()))
                    && !sha256(document.getAplSource()).equals(document.getLastDeployedChecksum())) continue;
            ProcessDefinitionEntity version = deploy(projectId, document, source);
            document.setLastDeploymentId(version.getDeploymentId());
            document.setLastDeployedChecksum(version.getChecksum());
            documents.save(document);
            if (before != null && before.getDeploymentId().equals(version.getDeploymentId())) continue;
            deployed.add(document.getProcessKey());
            audit.recordSuccess(AdminAuditActions.PROCESS_DEPLOY, AdminAuditActions.TARGET_PROCESS,
                    document.getProcessKey(), projectId, AdminAuditDetails.create()
                            .put("version", version.getVersion()).put("deploymentId", version.getDeploymentId())
                            .put("documentId", document.getId()).put("sourceRepository", source.repository())
                            .put("sourceRef", source.ref()).put("sourceCommit", source.commit()));
            adoptApprovedProposals(projectId, document, version);
        }

        Instant syncedAt = Instant.now();
        String previous = link.getLastCommit();
        link.setLastCommit(checkout.commit());
        link.setLastCommitMessage(truncate(checkout.message(), 255));
        link.setLastSyncedAt(syncedAt);
        link.setConflicts(null);
        link.setSyncState(GitSyncState.write(stateAfter(state, checkout, now,
                twoWay ? merge.fromStudio() : Set.of(), twoWay ? merge.studioFolders() : now.folders())));
        links.save(link);
        audit.recordSuccess(AdminAuditActions.PROJECT_GIT_SYNC, AdminAuditActions.TARGET_PROJECT, projectId, projectId,
                AdminAuditDetails.create().put("repository", link.getRepository()).put("branch", link.getBranch())
                        .change("commit", previous, checkout.commit()).put("deployed", deployed)
                        .put("keptRolledBack", kept.isEmpty() ? null : kept));
        return new Applied(List.copyOf(deployed), List.copyOf(kept));
    }

    /**
     * The files the project takes: those of the branch, with the ones only Studio changed. {@code fromGit} are the
     * files somebody changed in the branch, {@code fromStudio} those still to be sent, and {@code studioFolders}
     * the folders both sides agree on.
     */
    private record Merge(Map<String, byte[]> files, TreeSet<String> folders, Set<String> fromGit,
            Set<String> fromStudio, SortedSet<String> studioFolders) {}

    private Merge merge(String projectId, GitSyncState state, GitRemoteClient.Checkout checkout) {
        boolean first = state.files().isEmpty();
        ProjectState studio = archives.state(projectId);
        Map<String, byte[]> files = new java.util.TreeMap<>(checkout.files());
        Set<String> fromGit = new HashSet<>();
        Set<String> fromStudio = new HashSet<>();
        List<Conflict> conflicts = new ArrayList<>();
        for (String path : state.paths(studio, checkout.files())) {
            boolean git = state.changedInGit(path, checkout.files());
            boolean mine = state.changedInStudio(path, studio);
            byte[] branchContent = checkout.files().get(path);
            byte[] studioContent = studio.files().get(path);
            // The same change on both sides, for example a commit of ours that was sent but not recorded.
            if (git && mine && GitSyncState.same(path, branchContent, studioContent)) {
                if (first) fromGit.add(path);
                continue;
            }
            // Before the first synchronization a file that exists on one side only was not deleted on the other.
            if (git && mine && first && branchContent == null) git = false;
            if (git && mine && first && studioContent == null) mine = false;
            if (git && mine) {
                conflicts.add(new Conflict(path, GitSyncState.blobId(branchContent)));
            } else if (git) {
                fromGit.add(path);
            } else if (mine) {
                fromStudio.add(path);
                if (studioContent == null) files.remove(path);
                else files.put(path, studioContent);
            }
        }
        if (!conflicts.isEmpty()) throw new GitConflictException(conflicts);

        byte[] manifest = checkout.files().get(ProjectArchiveService.MANIFEST);
        TreeSet<String> branchFolders = new TreeSet<>(archives.manifestFolders(manifest));
        checkout.folders().stream().filter(path -> path.contains("/")).forEach(branchFolders::add);
        TreeSet<String> folders = new TreeSet<>(branchFolders);
        studio.folders().stream().filter(path -> !state.folders().contains(path)).forEach(folders::add);
        state.folders().stream().filter(path -> !studio.folders().contains(path)).forEach(folders::remove);
        files.put(ProjectArchiveService.MANIFEST, archives.mergeManifests(manifest,
                studio.files().get(ProjectArchiveService.MANIFEST), fromStudio, folders));
        return new Merge(files, folders, fromGit, fromStudio, branchFolders);
    }

    /** A file still to be sent keeps the fingerprint both sides last agreed on, so it stays a change of Studio. */
    private static GitSyncState stateAfter(GitSyncState before, GitRemoteClient.Checkout checkout, ProjectState now,
            Set<String> fromStudio, SortedSet<String> folders) {
        GitSyncState after = new GitSyncState(new java.util.TreeMap<>(), folders);
        for (String path : before.paths(now, checkout.files())) {
            GitSyncState.Side side = new GitSyncState.Side(GitSyncState.blobId(checkout.files().get(path)),
                    fromStudio.contains(path) ? before.side(path).studio() : now.fingerprints().get(path));
            if (side.git() != null || side.studio() != null) after.files().put(path, side);
        }
        return after;
    }

    /** A wrong repository or branch must not read as "every process was deleted". */
    private static void requireProject(GitRemoteClient.Checkout checkout) {
        boolean project = checkout.files().containsKey(ProjectArchiveService.MANIFEST)
                || checkout.files().keySet().stream().anyMatch(path -> path.endsWith(".apl.yaml")
                        || path.endsWith(".apl.yml"));
        if (project) return;
        throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.INVALID_REQUEST,
                "The branch holds no Abada project: no " + ProjectArchiveService.MANIFEST
                        + " at its root and no *.apl.yaml file under processes/");
    }

    /**
     * An emergency rollback stands until a commit changes that process: a push about something else must not bring
     * back the version somebody just took out of service.
     */
    private static boolean isRolledBack(ProjectProcessDocumentEntity document, ProcessDefinitionEntity current) {
        if (current == null || current.getRollbackOf() == null) return false;
        String branchChecksum = sha256(document.getAplSource());
        return !branchChecksum.equals(current.getChecksum())
                && branchChecksum.equals(document.getLastDeployedChecksum());
    }

    private ProcessDefinitionEntity deploy(String projectId, ProjectProcessDocumentEntity document,
            DeploymentSource source) {
        try {
            return engine.deploy(projectId, new ByteArrayInputStream(
                    document.getAplSource().getBytes(StandardCharsets.UTF_8)), BpmnParseOptions.defaults(), source);
        } catch (BpmnValidationException exception) {
            String path = archives.documentPath(projectId, document.getProcessKey()).orElse(document.getProcessKey());
            throw new ApiException(HttpStatus.BAD_REQUEST, ApiErrorCode.BPMN_VALIDATION_FAILED,
                    "Process cannot be deployed: " + path, Map.of("path", path, "issues", exception.getIssues()));
        }
    }

    /** Called processes before their callers, which pin the version they find; otherwise by key. */
    private List<ProjectProcessDocumentEntity> inCallOrder(String projectId) {
        Map<String, ProjectProcessDocumentEntity> byKey = new java.util.TreeMap<>();
        Map<String, Set<String>> calls = new HashMap<>();
        for (ProjectProcessDocumentEntity document : documents.findByProjectIdOrderByProcessKeyAsc(projectId)) {
            if (document.getStatus() != ProjectProcessDocumentEntity.Status.ACTIVE) continue;
            byKey.put(document.getProcessKey(), document);
            calls.put(document.getProcessKey(), documentService.calledProcessesOf(document.getAplSource()));
        }
        List<ProjectProcessDocumentEntity> ordered = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        byKey.keySet().forEach(key -> visit(key, byKey, calls, visited, ordered));
        return ordered;
    }

    private static void visit(String key, Map<String, ProjectProcessDocumentEntity> byKey,
            Map<String, Set<String>> calls, Set<String> visited, List<ProjectProcessDocumentEntity> ordered) {
        if (!byKey.containsKey(key) || !visited.add(key)) return;
        calls.get(key).forEach(called -> visit(called, byKey, calls, visited, ordered));
        ordered.add(byKey.get(key));
    }

    /** An approved Insight proposal is adopted by the version whose source is the one it proposed. */
    private void adoptApprovedProposals(String projectId, ProjectProcessDocumentEntity document,
            ProcessDefinitionEntity version) {
        for (InsightProposalEntity proposal : proposals.findByProjectIdAndStatusOrderByCreatedAtAsc(projectId,
                InsightProposalEntity.Status.APPROVED)) {
            if (!proposal.getDefinitionKey().equals(document.getProcessKey())
                    || !ProjectArchiveService.normalizeSource(proposal.getProposedSource())
                            .equals(ProjectArchiveService.normalizeSource(document.getAplSource()))) continue;
            proposal.setStatus(InsightProposalEntity.Status.ADOPTED);
            proposal.setAdoptedDeploymentId(version.getDeploymentId());
            proposal.setAdoptedVersion(version.getVersion());
            proposal.setUpdatedAt(Instant.now());
            proposals.save(proposal);
            audit.recordSuccess(AdminAuditActions.PROPOSAL_ADOPT, AdminAuditActions.TARGET_PROPOSAL,
                    String.valueOf(proposal.getId()), projectId, AdminAuditDetails.create()
                            .put("process", document.getProcessKey()).put("version", version.getVersion())
                            .put("deploymentId", version.getDeploymentId())
                            .put("sourceCommit", version.getSourceCommit()));
        }
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
