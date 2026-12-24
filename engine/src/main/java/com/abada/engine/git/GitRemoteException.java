package com.abada.engine.git;

/** The Git server could not be read; the message is safe to show and holds no credential. */
public class GitRemoteException extends RuntimeException {
    public GitRemoteException(String message) {
        super(message);
    }

    public GitRemoteException(String message, Throwable cause) {
        super(message, cause);
    }
}
