package com.bjarne.videoservice.urlimport.dto;

import com.bjarne.videoservice.catalog.entity.Visibility;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Starts a URL import (CLAUDE.md 9.9). Same metadata as an upload's InitiateUploadRequest - it
 * has to be fixed before the job runs - plus the source URL and the rights confirmation.
 *
 * @param rightsConfirmed the admin confirms the platform may publish this video. Required, but
 *                        it does not change who is liable for it (CLAUDE.md 12)
 */
public record ImportVideoRequest(
        @NotBlank @Size(max = 2048) String sourceUrl,
        @NotBlank @Size(max = 200) String title,
        @Size(max = 5000) String description,
        @NotNull Long categoryId,
        @NotNull Visibility visibility,
        @AssertTrue(message = "rightsConfirmed must be true") boolean rightsConfirmed) {
}
