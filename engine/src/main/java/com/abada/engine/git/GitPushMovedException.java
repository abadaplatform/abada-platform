package com.abada.engine.git;

/** Somebody pushed to the branch while a commit was prepared; the branch is read again first. */
class GitPushMovedException extends RuntimeException {
    GitPushMovedException() {
        super("The branch moved while the commit was prepared");
    }
}
