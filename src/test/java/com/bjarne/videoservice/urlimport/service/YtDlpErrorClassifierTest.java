package com.bjarne.videoservice.urlimport.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The messages are real yt-dlp 2026.11.23 output where marked "observed" (captured 2026-11-26),
 * the rest follows yt-dlp's wording for those cases.
 */
class YtDlpErrorClassifierTest {

    private final YtDlpErrorClassifier classifier = new YtDlpErrorClassifier();

    @Test
    void notFoundIsUnavailable() {
        // observed
        assertReason("ERROR: [generic] does-not-exist-xyz: Unable to download webpage: HTTP Error 404: Not Found "
                + "(caused by <HTTPError 404: Not Found>)", ImportFailureReason.UNAVAILABLE);
    }

    /**
     * yt-dlp appends "please report this issue" to an unreachable proxy too - it must not be
     * mistaken for a broken extractor, or a proxy outage would page "update yt-dlp".
     */
    @Test
    void unreachableProxyIsNetworkNotExtractorBroken() {
        // observed
        ImportFailedException e = classifier.classify("ERROR: [generic] mov_bbb: Unable to download webpage: "
                + "('Unable to connect to proxy', NewConnectionError(\"HTTPSConnection(host='127.0.0.1', port=9): "
                + "Failed to establish a new connection: [Errno 111] Connection refused\")) (caused by ProxyError(...)); "
                + "please report this issue on  https://github.com/yt-dlp/yt-dlp/issues?q= , filling out the "
                + "appropriate issue template. Confirm you are on the latest version using  yt-dlp -U");

        assertThat(e.reason()).isEqualTo(ImportFailureReason.NETWORK);
        assertThat(e.isPermanent()).isFalse();
    }

    @Test
    void dnsFailureIsNetwork() {
        // observed
        assertReason("ERROR: [generic] video: Unable to download webpage: HTTPSConnection(host='example.invalid', "
                + "port=443): Failed to resolve 'example.invalid' ([Errno -2] Name or service not known)",
                ImportFailureReason.NETWORK);
    }

    /** The egress proxy refusing a CONNECT - a redirect or embed led to an internal address. */
    @Test
    void proxyRefusalIsForbiddenTarget() {
        assertReason("ERROR: [generic] x: Unable to download webpage: ('Unable to connect to proxy', "
                + "OSError('Tunnel connection failed: 403 Forbidden'))", ImportFailureReason.FORBIDDEN_TARGET);
    }

    /** Mentions "Sign in" and "--cookies" - it is still the IP block, not a login wall. */
    @Test
    void youtubeBotCheckIsBlocked() {
        ImportFailedException e = classifier.classify("ERROR: [youtube] dQw4w9WgXcQ: Sign in to confirm you’re not "
                + "a bot. Use --cookies-from-browser or --cookies for the authentication.");

        assertThat(e.reason()).isEqualTo(ImportFailureReason.BLOCKED);
        assertThat(e.isPermanent()).isTrue();
    }

    @Test
    void ageGateIsLoginRequired() {
        assertReason("ERROR: [youtube] abc: Sign in to confirm your age. This video may be inappropriate for some users.",
                ImportFailureReason.LOGIN_REQUIRED);
    }

    @Test
    void unsupportedUrlAndMissingFormatsAreUnsupported() {
        assertReason("ERROR: Unsupported URL: https://video.example/about", ImportFailureReason.UNSUPPORTED);
        // observed - what the protocol filter produces for a site that only offers e.g. rtmp
        assertReason("ERROR: [generic] mov_bbb: Requested format is not available. Use --list-formats for a list "
                + "of available formats", ImportFailureReason.UNSUPPORTED);
    }

    @Test
    void drmIsDrm() {
        assertReason("ERROR: [someextractor] 123: This video is DRM protected", ImportFailureReason.DRM);
    }

    @Test
    void signatureFailureIsExtractorBroken() {
        assertReason("ERROR: [youtube] abc: nsig extraction failed: Some formats may be missing",
                ImportFailureReason.EXTRACTOR_BROKEN);
    }

    @Test
    void forbiddenFromTheSiteIsBlocked() {
        assertReason("ERROR: [generic] x: Unable to download webpage: HTTP Error 403: Forbidden",
                ImportFailureReason.BLOCKED);
    }

    /** Warnings often mention the same words as real errors; only the ERROR line decides. */
    @Test
    void warningsAreIgnoredWhenThereIsAnErrorLine() {
        assertReason("""
                WARNING: [youtube] Sign in to see more formats. Use --cookies
                ERROR: [youtube] abc: Video unavailable. This video has been removed by the uploader
                """, ImportFailureReason.UNAVAILABLE);
    }

    @Test
    void unknownErrorIsRetriedAndKeepsTheRawLineForTheLog() {
        ImportFailedException e = classifier.classify("ERROR: something nobody has seen before");

        assertThat(e.reason()).isEqualTo(ImportFailureReason.UNKNOWN);
        assertThat(e.isPermanent()).isFalse();
        assertThat(e.getMessage()).isEqualTo(ImportFailureReason.UNKNOWN.defaultMessage());
        assertThat(e.diagnostic()).contains("something nobody has seen before");
    }

    @Test
    void emptyOutputIsUnknown() {
        assertReason("", ImportFailureReason.UNKNOWN);
        assertReason(null, ImportFailureReason.UNKNOWN);
    }

    private void assertReason(String stderr, ImportFailureReason reason) {
        assertThat(classifier.classify(stderr).reason()).isEqualTo(reason);
    }
}
