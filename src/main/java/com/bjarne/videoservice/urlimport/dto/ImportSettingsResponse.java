package com.bjarne.videoservice.urlimport.dto;

/**
 * Lets the frontend show the import option only while app.import.enabled is on - one switch
 * (CLAUDE.md 9.9) instead of a second flag in the frontend's config.json, which is part of the
 * build and would need a release to change.
 */
public record ImportSettingsResponse(boolean enabled) {
}
