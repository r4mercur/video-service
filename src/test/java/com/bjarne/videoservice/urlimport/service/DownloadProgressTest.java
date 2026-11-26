package com.bjarne.videoservice.urlimport.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DownloadProgressTest {

    /** Observed 2026-11-26 for a direct file: exact total known, estimate "NA". */
    @Test
    void parsesExactTotal() {
        DownloadProgress progress = DownloadProgress.parse("VSPROGRESS mp4 261120 788493 NA").orElseThrow();

        assertThat(progress.formatId()).isEqualTo("mp4");
        assertThat(progress.downloadedBytes()).isEqualTo(261120);
        assertThat(progress.totalBytes()).isEqualTo(788493);
        assertThat(progress.fraction()).hasValueSatisfying(f -> assertThat(f).isBetween(0.33, 0.34));
    }

    /** Fragmented HLS/DASH only has an estimate, printed as a float. */
    @Test
    void fallsBackToTheEstimate() {
        DownloadProgress progress = DownloadProgress.parse("VSPROGRESS 137 5000000 NA 1.0E7").orElseThrow();

        assertThat(progress.totalBytes()).isEqualTo(10_000_000L);
        assertThat(progress.fraction()).contains(0.5);
    }

    @Test
    void unknownTotalHasNoFraction() {
        assertThat(DownloadProgress.parse("VSPROGRESS 137 5000 NA NA").orElseThrow().fraction()).isEmpty();
    }

    @Test
    void ignoresEverythingElse() {
        assertThat(DownloadProgress.parse("[download] Destination: source.mp4")).isEmpty();
        assertThat(DownloadProgress.parse("VSFILE /tmp/source.mp4")).isEmpty();
        assertThat(DownloadProgress.parse("VSPROGRESS mp4 NA NA NA")).isEmpty();
        assertThat(DownloadProgress.parse(null)).isEmpty();
    }
}
