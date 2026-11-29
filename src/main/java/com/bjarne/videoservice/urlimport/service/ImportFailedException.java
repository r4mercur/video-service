package com.bjarne.videoservice.urlimport.service;

/**
 * A URL import that cannot (or not yet) succeed. {@link #getMessage()} is the admin-facing text
 * and safe to store and return; {@link #diagnostic()} holds the raw tool output for the log only.
 */
public class ImportFailedException extends RuntimeException {

    private final ImportFailureReason reason;
    private final String diagnostic;

    public ImportFailedException(ImportFailureReason reason) {
        this(reason, reason.defaultMessage(), null, null);
    }

    public ImportFailedException(ImportFailureReason reason, String message) {
        this(reason, message, null, null);
    }

    public ImportFailedException(ImportFailureReason reason, String message, String diagnostic, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.diagnostic = diagnostic;
    }

    public ImportFailureReason reason() {
        return reason;
    }

    public boolean isPermanent() {
        return reason.permanent();
    }

    public String diagnostic() {
        return diagnostic;
    }
}
