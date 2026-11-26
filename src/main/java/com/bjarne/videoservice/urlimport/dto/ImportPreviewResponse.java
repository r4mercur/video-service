package com.bjarne.videoservice.urlimport.dto;

import com.bjarne.videoservice.urlimport.service.ImportMetadata;

/**
 * What an import of a URL would bring in, for the admin to check before starting it. Deliberately
 * no thumbnail URL: the frontend would load it from the third-party site, handing the admin's IP
 * to that site and requiring a CSP exception (CLAUDE.md 9.9).
 *
 * @param durationSeconds    null when the site doesn't report it (common for direct file links)
 * @param estimatedSizeBytes null when unknown; a lower bound when only some streams report a size
 * @param height             resolution yt-dlp would pick, null when unknown
 */
public record ImportPreviewResponse(
        String title,
        String uploader,
        String siteName,
        Integer durationSeconds,
        Long estimatedSizeBytes,
        Integer height) {

    public static ImportPreviewResponse from(ImportMetadata metadata) {
        return new ImportPreviewResponse(
                metadata.title(),
                metadata.uploader(),
                metadata.siteName(),
                metadata.durationSeconds() != null ? (int) Math.round(metadata.durationSeconds()) : null,
                metadata.knownSizeBytes(),
                metadata.height());
    }
}
