package com.abada.engine.git;

/** The repository answered but holds nothing yet, as one that was just created. */
class GitEmptyRepositoryException extends GitRemoteException {
    GitEmptyRepositoryException(String branch) {
        super("The repository is empty: branch '" + branch + "' does not exist yet. Push a first commit, or link it "
                + "with changes made in Studio and in Git (TWO_WAY) to have the branch created");
    }
}
