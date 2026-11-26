package com.bjarne.videoservice.urlimport.service;

import java.util.Optional;

/**
 * One progress line of a yt-dlp download, as printed by YtDlpRunner's {@code --progress-template}:
 * {@code VSPROGRESS <format_id> <downloaded_bytes> <total_bytes> <total_bytes_estimate>}, where yt-dlp
 * prints "NA" for unknown values (observed 2026-11-26: a direct file reports its total, the
 * estimate stays NA; fragmented HLS/DASH downloads only have the estimate).
 *
 * @param totalBytes the exact total if known, otherwise the estimate; null if neither is known
 */
public record DownloadProgress(String formatId, long downloadedBytes, Long totalBytes) {

    static final String PREFIX = "VSPROGRESS ";

    public static Optional<DownloadProgress> parse(String line) {
        if (line == null || !line.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String[] parts = line.substring(PREFIX.length()).trim().split("\\s+");
        if (parts.length != 4) {
            return Optional.empty();
        }
        Long downloaded = number(parts[1]);
        if (downloaded == null) {
            return Optional.empty();
        }
        Long total = number(parts[2]);
        if (total == null) {
            total = number(parts[3]);
        }
        return Optional.of(new DownloadProgress(parts[0], downloaded, total));
    }

    /** 0.0-1.0 within this format's stream, or empty if the total is unknown. */
    public Optional<Double> fraction() {
        if (totalBytes == null || totalBytes <= 0) {
            return Optional.empty();
        }
        return Optional.of(Math.min(1.0, (double) downloadedBytes / totalBytes));
    }

    private static Long number(String value) {
        try {
            // yt-dlp prints estimates as floats ("1.23456e+07" or "12345678.0").
            return Math.round(Double.parseDouble(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
