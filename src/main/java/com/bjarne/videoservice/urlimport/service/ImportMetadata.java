package com.bjarne.videoservice.urlimport.service;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The parts of yt-dlp's {@code -J} output the import cares about. Many fields are optional: a
 * direct file link through the generic extractor carries neither duration nor height (observed
 * 2026-11-26), so every check on them has to treat "unknown" as "check again after the download".
 *
 * @param playlist           a playlist, channel or other multi-video page
 * @param live               live, upcoming or just-ended stream - no defined end, or not processed yet
 * @param requestedFormatIds the formats yt-dlp picked; two for split video+audio, one otherwise
 * @param knownSizeBytes     sum of the sizes yt-dlp knows or estimates for those formats - a lower
 *                           bound when only some are known, null when none are
 * @param extractorKey       yt-dlp's extractor, e.g. "Youtube" or "Generic"
 * @param siteName           the page's domain, for display
 */
public record ImportMetadata(
        boolean playlist,
        boolean live,
        String title,
        String uploader,
        String siteName,
        String extractorKey,
        Double durationSeconds,
        Integer height,
        Long knownSizeBytes,
        List<String> requestedFormatIds) {

    private static final Set<String> LIVE_STATUSES = Set.of("is_live", "is_upcoming", "post_live");

    public static ImportMetadata from(JsonNode root) {
        String type = text(root, "_type");
        boolean playlist = "playlist".equals(type) || "multi_video".equals(type) || root.has("entries");
        boolean live = root.path("is_live").asBoolean(false)
                || LIVE_STATUSES.contains(String.valueOf(text(root, "live_status")));

        List<String> formatIds = new ArrayList<>();
        Long size = null;
        JsonNode requested = root.path("requested_formats");
        if (requested.isArray() && !requested.isEmpty()) {
            for (JsonNode format : requested) {
                addIfPresent(formatIds, text(format, "format_id"));
                size = addSize(size, format);
            }
        } else if (text(root, "format_id") != null) {
            formatIds.add(text(root, "format_id"));
            size = addSize(size, root);
        }

        String uploader = firstText(root, "uploader", "channel", "uploader_id");
        return new ImportMetadata(
                playlist,
                live,
                text(root, "title"),
                uploader,
                firstText(root, "webpage_url_domain", "extractor"),
                text(root, "extractor_key"),
                root.path("duration").isNumber() ? root.path("duration").asDouble() : null,
                root.path("height").isNumber() ? root.path("height").asInt() : null,
                size,
                List.copyOf(formatIds));
    }

    /** Bounded tag value for the import metrics - never the raw extractor or host. */
    public String sourceKind() {
        return extractorKey != null && extractorKey.toLowerCase(Locale.ROOT).startsWith("youtube") ? "youtube" : "other";
    }

    private static Long addSize(Long total, JsonNode format) {
        JsonNode exact = format.path("filesize");
        JsonNode approx = format.path("filesize_approx");
        Long bytes = exact.isNumber() ? Long.valueOf(exact.asLong()) : approx.isNumber() ? Long.valueOf(approx.asLong()) : null;
        if (bytes == null) {
            return total;
        }
        return total == null ? bytes : total + bytes;
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString()) {
            return null;
        }
        String text = value.asString();
        return text.isBlank() ? null : text;
    }

    private static void addIfPresent(List<String> list, String value) {
        if (value != null) {
            list.add(value);
        }
    }
}
