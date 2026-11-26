package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.config.UploadProperties;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link ImportMetadata} parsing and the up-front {@link ImportMetadataPolicy} checks. */
class ImportMetadataTest {

    private static final long MAX_BYTES = 3_145_728_000L;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ImportMetadataPolicy policy = new ImportMetadataPolicy(
            new UploadProperties(MAX_BYTES, 104_857_600L, Duration.ofHours(3), Duration.ofDays(1)));

    /** Observed 2026-11-26 for a direct file link: no duration, no height, no size. */
    @Test
    void directFileLinkHasNoDurationOrSizeAndStillPasses() {
        ImportMetadata metadata = parse("""
                {"_type": "video", "title": "mov_bbb", "extractor": "generic", "extractor_key": "Generic",
                 "webpage_url_domain": "w3schools.com", "format_id": "mp4", "filesize_approx": null, "ext": "mp4"}
                """);

        assertThat(metadata.title()).isEqualTo("mov_bbb");
        assertThat(metadata.siteName()).isEqualTo("w3schools.com");
        assertThat(metadata.durationSeconds()).isNull();
        assertThat(metadata.knownSizeBytes()).isNull();
        assertThat(metadata.requestedFormatIds()).containsExactly("mp4");
        assertThat(metadata.sourceKind()).isEqualTo("other");
        policy.validate(metadata);
    }

    @Test
    void splitVideoAndAudioSumTheirSizes() {
        ImportMetadata metadata = parse("""
                {"_type": "video", "title": "Clip", "uploader": "Someone", "extractor_key": "Youtube",
                 "webpage_url_domain": "youtube.com", "duration": 120.5, "height": 1080,
                 "requested_formats": [
                   {"format_id": "137", "filesize": 1000},
                   {"format_id": "140", "filesize_approx": 200}
                 ]}
                """);

        assertThat(metadata.requestedFormatIds()).containsExactly("137", "140");
        assertThat(metadata.knownSizeBytes()).isEqualTo(1200L);
        assertThat(metadata.durationSeconds()).isEqualTo(120.5);
        assertThat(metadata.height()).isEqualTo(1080);
        assertThat(metadata.uploader()).isEqualTo("Someone");
        assertThat(metadata.sourceKind()).isEqualTo("youtube");
    }

    @Test
    void playlistIsRejected() {
        assertRejected("""
                {"_type": "playlist", "title": "Uploads", "entries": []}
                """, ImportFailureReason.PLAYLIST);
    }

    @Test
    void liveAndUpcomingStreamsAreRejected() {
        assertRejected("""
                {"_type": "video", "is_live": true, "format_id": "hls-1"}
                """, ImportFailureReason.LIVE);
        assertRejected("""
                {"_type": "video", "live_status": "is_upcoming", "format_id": "hls-1"}
                """, ImportFailureReason.LIVE);
    }

    @Test
    void videoOverTwoHoursIsRejected() {
        assertRejected("""
                {"_type": "video", "duration": 7201, "format_id": "18"}
                """, ImportFailureReason.TOO_LONG);
    }

    @Test
    void videoOverTheSizeLimitIsRejectedWithBothNumbers() {
        assertThatThrownBy(() -> policy.validate(parse("""
                {"_type": "video", "duration": 60, "format_id": "22", "filesize": 4000000000}
                """)))
                .isInstanceOfSatisfying(ImportFailedException.class, e -> {
                    assertThat(e.reason()).isEqualTo(ImportFailureReason.TOO_LARGE);
                    assertThat(e.getMessage()).contains("3814 MB").contains("3000 MB");
                });
    }

    @Test
    void noSelectableFormatIsUnsupported() {
        assertRejected("""
                {"_type": "video", "title": "Nothing to download"}
                """, ImportFailureReason.UNSUPPORTED);
    }

    private void assertRejected(String json, ImportFailureReason reason) {
        assertThatThrownBy(() -> policy.validate(parse(json)))
                .isInstanceOfSatisfying(ImportFailedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private ImportMetadata parse(String json) {
        return ImportMetadata.from(objectMapper.readTree(json));
    }
}
