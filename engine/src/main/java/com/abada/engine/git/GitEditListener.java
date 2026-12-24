package com.abada.engine.git;

import com.abada.engine.persistence.entity.ProjectGitLinkEntity;
import com.abada.engine.persistence.entity.ProjectGitLinkEntity.Mode;
import com.abada.engine.persistence.repository.ProjectGitLinkRepository;
import com.abada.engine.project.ProjectAccessService.ProjectEdited;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Plans the commit of a change made in Studio (G4). It runs after the edit is saved and in its own transaction, so
 * an edit never waits for a lock while it holds others. An event lost in a crash only delays the commit until the
 * next scheduled check, which compares the files themselves.
 */
@Component
class GitEditListener {
    private static final int MAX_EDITORS = 20;

    private final ProjectGitLinkRepository links;
    private final GitProperties properties;

    GitEditListener(ProjectGitLinkRepository links, GitProperties properties) {
        this.links = links;
        this.properties = properties;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void edited(ProjectEdited event) {
        ProjectGitLinkEntity link = links.findForUpdate(event.projectId()).orElse(null);
        if (link == null || link.getMode() != Mode.TWO_WAY) return;
        Instant now = Instant.now();
        Instant plannedBefore = properties.commitDue(link);
        if (link.getFirstEditedAt() == null) link.setFirstEditedAt(now);
        link.setEditedAt(now);
        link.setEditedBy(withEditor(link.getEditedBy(), event.username()));
        Instant due = properties.commitDue(link);
        // After a failure the growing delay stands; otherwise the check follows the edits.
        if (link.getAttempts() == 0
                && (due.isBefore(link.getNextCheckAt()) || link.getNextCheckAt().equals(plannedBefore))) {
            link.setNextCheckAt(due);
        }
        links.save(link);
    }

    /** One name a line, the latest editor first. */
    private static String withEditor(String editors, String username) {
        Set<String> names = new LinkedHashSet<>();
        names.add(username.replaceAll("[\\r\\n]", " "));
        if (editors != null) names.addAll(List.of(editors.split("\n")));
        return String.join("\n", names.stream().limit(MAX_EDITORS).toList());
    }
}
