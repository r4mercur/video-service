package com.bjarne.videoservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Admin URL import via yt-dlp (CLAUDE.md 9.9).
 *
 * @param enabled             feature flag - off by default, switched on per environment once the
 *                            legal question (CLAUDE.md 12) is settled and the target sites work
 *                            from the server's IP
 * @param ytDlpCommand        the command that runs yt-dlp; a list rather than a path so tests can
 *                            run a fake as {@code java -cp ... FakeYtDlp}
 * @param jsRuntime           passed as {@code --js-runtimes}; yt-dlp needs one for YouTube's player
 *                            challenges. Blank leaves yt-dlp's own default
 * @param proxyUrl            the egress proxy every yt-dlp request goes through - the SSRF guard.
 *                            Required while the feature is enabled, see the compact constructor
 * @param previewTimeout      metadata lookup in the request thread (preview endpoint)
 * @param metadataTimeout     metadata lookup at the start of the worker job
 * @param downloadTimeout     the download itself; must stay below app.transcode.stale-job-timeout
 *                            together with the source upload, or the job is reclaimed mid-run
 * @param maxHeight           highest resolution worth downloading - the ladder ends at 1080p
 * @param maxUrlLength        longest accepted source URL
 * @param concurrentFragments yt-dlp {@code -N}: parallel fragment downloads for HLS/DASH sources
 */
@ConfigurationProperties(prefix = "app.import")
public record ImportProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("yt-dlp") List<String> ytDlpCommand,
        @DefaultValue("deno") String jsRuntime,
        String proxyUrl,
        @DefaultValue("PT30S") Duration previewTimeout,
        @DefaultValue("PT2M") Duration metadataTimeout,
        @DefaultValue("PT90M") Duration downloadTimeout,
        @DefaultValue("1080") int maxHeight,
        @DefaultValue("2048") int maxUrlLength,
        @DefaultValue("4") int concurrentFragments) {

    public ImportProperties {
        // Fail at startup rather than at the first import: without the proxy, yt-dlp would reach
        // every internal address the container can (CLAUDE.md 9.9, SSRF).
        if (enabled && (proxyUrl == null || proxyUrl.isBlank())) {
            throw new IllegalStateException(
                    "app.import.proxy-url must be set while app.import.enabled=true - URL imports never run without the egress proxy");
        }
        if (ytDlpCommand == null || ytDlpCommand.isEmpty()) {
            throw new IllegalStateException("app.import.yt-dlp-command must not be empty");
        }
    }
}
