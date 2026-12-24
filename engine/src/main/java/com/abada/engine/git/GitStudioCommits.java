package com.abada.engine.git;

import com.abada.engine.audit.AdminAuditActions;
import com.abada.engine.audit.AdminAuditDetails;
import com.abada.engine.audit.AdminAuditRecorder;
import com.abada.engine.git.GitCommitApplier.LeaseLostException;
import com.abada.engine.git.GitSyncState.Side;
import com.abada.engine.persistence.entity.ProcessDefinitionEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.Mode;
import com.abada.engine.persistence.repository.ProcessDefinitionRepository;
import com.abada.engine.persistence.repository.ProjectGitLinkRepository;
import com.abada.engine.persistence.repository.ProjectProcessDocumentRepository;
import com.abada.engine.project.ProjectAccessService;
import com.abada.engine.project.ProjectArchiveService;
import com.abada.engine.project.ProjectArchiveService.ProjectState;
import java.time.Instant;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The changes made in Studio as commits of the linked branch (G4). What to send is read in one transaction, sent
 * outside of any, and recorded in another; a crash in between is repaired by the next check, which finds the same
 * content on both sides.
 */
@Service
public class GitStudioCommits {
    private static final int MAX_LISTED = 50;

    /** The files to write in the branch (null deletes one), read from the project at {@code readAt}. */
    record Outgoing(SortedMap<String, byte[]> writes, ProjectState project, List<String> editors, Instant readAt) {
        String message() {
            List<String> paths = writes.keySet().stream()
                    .filter(path -> !path.equals(ProjectArchiveService.MANIFEST)).toList();
            StringBuilder text = new StringBuilder(paths.size() == 1
                    ? (writes.get(paths.getFirst()) == null ? "Remove " : "Update ") + paths.getFirst()
                    : paths.isEmpty() ? "Update the project folders"
                    : "Update " + paths.size() + " files from Abada Studio");
            text.append("\n\nChanged in Abada Studio.\n");
            if (paths.size() > 1) {
                paths.stream().limit(MAX_LISTED).forEach(path -> text.append("- ").append(path)
                        .append(writes.get(path) == null ? " (removed)" : "").append('\n'));
                if (paths.size() > MAX_LISTED) text.append("- …\n");
            }
            return text.toString();
        }
    }

    private final ProjectGitLinkRepository links;
    private final ProjectProcessDocumentRepository documents;
    private final ProcessDefinitionRepository definitions;
    private final ProjectAccessService access;
    private final ProjectArchiveService archives;
    private final GitProperties properties;
    private final AdminAuditRecorder audit;

    public GitStudioCommits(ProjectGitLinkRepository links, ProjectProcessDocumentRepository documents,
            ProcessDefinitionRepository definitions, ProjectAccessService access, ProjectArchiveService archives,
            GitProperties properties, AdminAuditRecorder audit) {
        this.links = links;
        this.documents = documents;
        this.definitions = definitions;
        this.access = access;
        this.archives = archives;
        this.properties = properties;
        this.audit = audit;
    }

    /** What Studio changed since the last synchronization; null while nothing is to be sent, or people still edit. */
    @Transactional
    public Outgoing outgoing(String projectId, String leaseOwner, boolean now) {
        ProjectGitLinkEntity link = held(projectId, leaseOwner);
        if (link.getMode() != Mode.TWO_WAY || link.getLastCommit() == null) return null;
        Instant readAt = Instant.now();
        Instant due = properties.commitDue(link);
        if (!now && due != null && due.isAfter(readAt)) return null;
        GitSyncState state = GitSyncState.parse(link.getSyncState());
        ProjectState project = access.asGitSync(projectId, () -> archives.state(projectId));
        SortedMap<String, byte[]> writes = new TreeMap<>();
        for (String path : state.paths(project, java.util.Map.of())) {
            if (state.changedInStudio(path, project)) writes.put(path, project.files().get(path));
        }
        if (writes.isEmpty() && project.folders().equals(state.folders())) {
            traceDeployments(link, project);
            settle(link, readAt);
            return null;
        }
        writes.put(ProjectArchiveService.MANIFEST, project.files().get(ProjectArchiveService.MANIFEST));
        String by = link.getEditedBy();
        return new Outgoing(writes, project, by == null ? List.of(link.getLinkedBy()) : List.of(by.split("\n")), readAt);
    }

    /** The commit is in the branch: both sides are the same for the files it carried. */
    @Transactional
    public void sent(String projectId, String leaseOwner, Outgoing outgoing, String commit) {
        ProjectGitLinkEntity link = held(projectId, leaseOwner);
        GitSyncState state = GitSyncState.parse(link.getSyncState());
        outgoing.writes().forEach((path, content) -> {
            if (path.equals(ProjectArchiveService.MANIFEST)) return;
            if (content == null) state.files().remove(path);
            else state.files().put(path, new Side(GitSyncState.blobId(content), outgoing.project().fingerprints().get(path)));
        });
        String previous = link.getLastCommit();
        link.setSyncState(GitSyncState.write(new GitSyncState(state.files(), outgoing.project().folders())));
        link.setLastCommit(commit);
        String subject = outgoing.message().lines().findFirst().orElse("");
        link.setLastCommitMessage(subject.length() > 255 ? subject.substring(0, 255) : subject);
        link.setLastSyncedAt(Instant.now());
        traceDeployments(link, outgoing.project());
        settle(link, outgoing.readAt());
        access.asGitSync(projectId, () -> {
            audit.recordSuccess(AdminAuditActions.PROJECT_GIT_PUSH, AdminAuditActions.TARGET_PROJECT, projectId,
                    projectId, AdminAuditDetails.create().put("repository", link.getRepository())
                            .put("branch", link.getBranch()).change("commit", previous, commit)
                            .put("files", outgoing.writes().keySet().stream()
                                    .filter(path -> !path.equals(ProjectArchiveService.MANIFEST))
                                    .limit(MAX_LISTED).toList())
                            .put("editedBy", outgoing.editors()));
            return null;
        });
    }

    /** Edits made after the files were read wait for the next commit. */
    private void settle(ProjectGitLinkEntity link, Instant readAt) {
        if (link.getEditedAt() != null) {
            if (link.getEditedAt().isAfter(readAt)) {
                link.setFirstEditedAt(link.getEditedAt());
            } else {
                link.setFirstEditedAt(null);
                link.setEditedAt(null);
                link.setEditedBy(null);
            }
        }
        links.save(link);
    }

    /** A version deployed from Studio gets the commit that holds its source, once there is one. */
    private void traceDeployments(ProjectGitLinkEntity link, ProjectState project) {
        for (var document : documents.findByProjectIdOrderByProcessKeyAsc(link.getProjectId())) {
            String path = project.processPaths().get(document.getProcessKey());
            if (path == null) continue;
            ProcessDefinitionEntity version = definitions.findFirstByProjectIdAndProcessKeyOrderByVersionDesc(
                    link.getProjectId(), document.getProcessKey()).orElse(null);
            if (version == null || version.getSourceCommit() != null || version.getRollbackOf() != null
                    || !version.getChecksum().equals(GitCommitApplier.sha256(document.getAplSource()))) continue;
            // Edited again since the files were read: this source is not the one in the commit.
            if (!GitSyncState.same(path, project.files().get(path), document.getAplSource()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8))) continue;
            version.setSourceRepository(link.getRepository());
            version.setSourceRef(link.getBranch());
            version.setSourceCommit(link.getLastCommit());
            definitions.save(version);
        }
    }

    private ProjectGitLinkEntity held(String projectId, String leaseOwner) {
        return links.findForUpdate(projectId).filter(row -> leaseOwner.equals(row.getLeaseOwner()))
                .orElseThrow(LeaseLostException::new);
    }
}
