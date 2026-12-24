package com.abada.engine.git;

import com.abada.engine.git.GitSyncState.Conflict;
import java.util.List;

/** Files changed both in Studio and in the branch since the last synchronization (G4); a person must choose. */
class GitConflictException extends RuntimeException {
    private final transient List<Conflict> conflicts;

    GitConflictException(List<Conflict> conflicts) {
        super(conflicts.size() + " file(s) changed both in Studio and in the branch. Nothing was changed on either "
                + "side; choose the version to keep for each file");
        this.conflicts = List.copyOf(conflicts);
    }

    List<Conflict> conflicts() {
        return conflicts;
    }
}
