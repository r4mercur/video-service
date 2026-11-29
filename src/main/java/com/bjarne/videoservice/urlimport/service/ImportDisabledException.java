package com.bjarne.videoservice.urlimport.service;

/** app.import.enabled is off (CLAUDE.md 9.9) - answered with 503, see ImportExceptionHandler. */
public class ImportDisabledException extends RuntimeException {

    public ImportDisabledException() {
        super("URL import is currently disabled.");
    }
}
