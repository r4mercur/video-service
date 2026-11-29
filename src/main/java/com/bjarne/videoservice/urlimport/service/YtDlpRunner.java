package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.config.ImportProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs yt-dlp as an external process, like FfmpegRunner does for ffmpeg (CLAUDE.md 3.1, 9.9).
 * Separate from FfmpegRunner because yt-dlp's {@code -J} JSON on stdout must not be mixed with
 * the warnings it writes to stderr.
 *
 * <p>Every invocation carries the same SSRF-relevant options (CLAUDE.md 9.9):
 * <ul>
 *   <li>{@code --proxy} plus the proxy environment variables - the egress proxy refuses internal
 *       addresses; the variables cover child processes such as ffmpeg;</li>
 *   <li>{@link #FORMAT}: only http(s), HLS and DASH formats. Anything else (rtmp, rtsp, mms, ...)
 *       would be fetched by ffmpeg or another external tool over a protocol the HTTP proxy does
 *       not see;</li>
 *   <li>{@code --downloader native}: HLS and DASH are fetched by yt-dlp itself, through the
 *       proxy, never handed to ffmpeg; ffmpeg only merges local files;</li>
 *   <li>{@code --ignore-config}, {@code --no-plugin-dirs}, {@code --no-cache-dir}: nothing on the
 *       server's disk changes what yt-dlp does;</li>
 *   <li>the URL comes after {@code --}, so it can never be read as an option.</li>
 * </ul>
 */
@Component
public class YtDlpRunner {

    private static final Logger log = LoggerFactory.getLogger(YtDlpRunner.class);

    /** yt-dlp format filter limiting protocols to what goes through the HTTP proxy. */
    static final String PROTOCOL_FILTER = "[protocol~='^(https?|m3u8(_native)?|http_dash_segments(_generator)?)$']";

    /**
     * Best video plus best audio, or the best single file - both restricted by
     * {@link #PROTOCOL_FILTER}. The resolution cap and the H.264/AAC preference live in the sort
     * order instead ({@link #formatSort}), so a site without height metadata still works.
     */
    static final String FORMAT = "bv*" + PROTOCOL_FILTER + "+ba" + PROTOCOL_FILTER + "/b" + PROTOCOL_FILTER;

    static final String FILE_PREFIX = "VSFILE ";

    private static final String PROGRESS_TEMPLATE = "download:" + DownloadProgress.PREFIX
            + "%(info.format_id)s %(progress.downloaded_bytes)s %(progress.total_bytes)s %(progress.total_bytes_estimate)s";

    private final ImportProperties properties;
    private final YtDlpErrorClassifier errorClassifier;

    public YtDlpRunner(ImportProperties properties, YtDlpErrorClassifier errorClassifier) {
        this.properties = properties;
        this.errorClassifier = errorClassifier;
    }

    /**
     * {@code yt-dlp -J}: metadata and the format choice, without downloading anything.
     *
     * @return the JSON yt-dlp printed
     */
    public String fetchMetadataJson(URI url, Duration timeout) {
        List<String> command = baseCommand();
        command.add("--dump-single-json");
        command.add("--");
        command.add(url.toString());

        ProcessResult result = run(command, timeout, null, null);
        if (result.exitCode() != 0) {
            throw errorClassifier.classify(result.stderr());
        }
        return result.stdout();
    }

    /**
     * Downloads exactly what {@code infoJson} (the output of {@link #fetchMetadataJson}) describes,
     * so the file is the one the metadata was validated for and the site is not asked twice.
     * Split video and audio are merged into mp4, or mkv if the codecs don't fit mp4.
     *
     * @param maxFileSizeBytes per-stream cap passed to yt-dlp as an early abort; the caller still
     *                         has to check the merged file
     * @return the downloaded file
     */
    public Path download(Path infoJson, Path outputDir, long maxFileSizeBytes,
                         Consumer<DownloadProgress> onProgress, Duration timeout) {
        List<String> command = baseCommand();
        command.addAll(List.of(
                "--merge-output-format", "mp4/mkv",
                "--no-mtime",
                "--concurrent-fragments", String.valueOf(properties.concurrentFragments()),
                "--max-filesize", String.valueOf(maxFileSizeBytes),
                "--newline",
                "--progress",
                "--progress-template", PROGRESS_TEMPLATE,
                // after_move fires once the final (merged) file is in place.
                "--print", "after_move:" + FILE_PREFIX + "%(filepath)s",
                "--no-simulate",
                "-o", outputDir.resolve("source.%(ext)s").toString(),
                "--load-info-json", infoJson.toString()));

        List<String> files = new ArrayList<>();
        ProcessResult result = run(command, timeout, outputDir.getParent(), line -> {
            if (line.startsWith(FILE_PREFIX)) {
                files.add(line.substring(FILE_PREFIX.length()).strip());
            } else {
                DownloadProgress.parse(line).ifPresent(onProgress);
            }
        });
        if (result.exitCode() != 0) {
            throw errorClassifier.classify(result.stderr());
        }
        if (files.isEmpty()) {
            // yt-dlp exits 0 when --max-filesize skips a stream: nothing was written.
            String output = (result.stdout() + "\n" + result.stderr());
            if (output.contains("max-filesize")) {
                throw new ImportFailedException(ImportFailureReason.TOO_LARGE,
                        ImportFailureReason.TOO_LARGE.defaultMessage(), YtDlpErrorClassifier.errorLines(output), null);
            }
            throw new ImportFailedException(ImportFailureReason.UNKNOWN,
                    "yt-dlp reported success but produced no file.", YtDlpErrorClassifier.errorLines(output), null);
        }
        Path file = Path.of(files.getLast());
        if (!Files.isRegularFile(file) || !file.toAbsolutePath().normalize().startsWith(outputDir.toAbsolutePath().normalize())) {
            throw new ImportFailedException(ImportFailureReason.UNKNOWN,
                    "yt-dlp reported a file that does not exist in the download directory.", file.toString(), null);
        }
        return file;
    }

    private List<String> baseCommand() {
        List<String> command = new ArrayList<>(properties.ytDlpCommand());
        command.addAll(List.of(
                "--ignore-config",
                "--no-plugin-dirs",
                "--no-cache-dir",
                "--no-playlist",
                "--downloader", "native",
                "--socket-timeout", "30",
                "--retries", "3",
                "--fragment-retries", "10",
                "--format", FORMAT,
                "--format-sort", formatSort()));
        if (properties.proxyUrl() != null && !properties.proxyUrl().isBlank()) {
            command.add("--proxy");
            command.add(properties.proxyUrl());
        }
        if (properties.jsRuntime() != null && !properties.jsRuntime().isBlank()) {
            command.add("--js-runtimes");
            command.add(properties.jsRuntime());
        }
        return command;
    }

    /**
     * Taken over from streamgrab's yt-dlp engine: resolution first (capped at the top of the
     * ladder - no point downloading 4K that gets scaled to 1080p), then frame rate, then H.264/AAC
     * at equal resolution. H.264/AAC sources are only remuxed by RenditionPlanner instead of
     * re-encoded, which saves most of the transcode time.
     */
    String formatSort() {
        return "res:" + properties.maxHeight() + ",fps,vcodec:h264,acodec:aac";
    }

    private ProcessResult run(List<String> command, Duration timeout, Path workingDirectory, Consumer<String> onStdoutLine) {
        log.debug("Running: {}", String.join(" ", command));
        ProcessBuilder builder = new ProcessBuilder(command);
        if (workingDirectory != null) {
            builder.directory(workingDirectory.toFile());
        }
        configureProxyEnvironment(builder.environment());

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new ImportFailedException(ImportFailureReason.EXTRACTOR_BROKEN,
                    "yt-dlp is not installed or cannot be started on this server.", e.getMessage(), e);
        }
        // Nothing is ever written to yt-dlp's stdin; closing it makes an unexpected prompt fail fast.
        try {
            process.getOutputStream().close();
        } catch (IOException ignored) {
            // nothing to do
        }

        StreamCollector stdout = new StreamCollector(process.getInputStream(), onStdoutLine, Integer.MAX_VALUE);
        StreamCollector stderr = new StreamCollector(process.getErrorStream(), null, 64 * 1024);
        stdout.start();
        stderr.start();

        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyTree(process);
            throw new ImportFailedException(ImportFailureReason.UNKNOWN, ImportFailureReason.UNKNOWN.defaultMessage(),
                    "interrupted", e);
        }
        if (!finished) {
            destroyTree(process);
            throw new ImportFailedException(ImportFailureReason.TIMEOUT,
                    "The site did not deliver the video within " + timeout.toMinutes() + " minutes.");
        }
        stdout.awaitEnd();
        stderr.awaitEnd();
        return new ProcessResult(process.exitValue(), stdout.text(), stderr.text());
    }

    /**
     * yt-dlp starts ffmpeg (merging) and the JS runtime as children; destroying only the parent
     * would leave them running past the timeout.
     */
    private static void destroyTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private void configureProxyEnvironment(Map<String, String> environment) {
        environment.remove("NO_PROXY");
        environment.remove("no_proxy");
        String proxy = properties.proxyUrl();
        if (proxy == null || proxy.isBlank()) {
            return;
        }
        for (String name : List.of("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy")) {
            environment.put(name, proxy);
        }
    }

    record ProcessResult(int exitCode, String stdout, String stderr) {
    }

    /**
     * Drains one output stream on its own thread - both streams must be read concurrently, or a
     * full stderr pipe blocks yt-dlp while we wait on stdout. Keeps at most {@code maxChars},
     * dropping the oldest output first.
     */
    private static final class StreamCollector extends Thread {

        private final InputStream stream;
        private final Consumer<String> onLine;
        private final int maxChars;
        private final StringBuilder text = new StringBuilder();

        StreamCollector(InputStream stream, Consumer<String> onLine, int maxChars) {
            super("yt-dlp-output-reader");
            setDaemon(true);
            this.stream = stream;
            this.onLine = onLine;
            this.maxChars = maxChars;
        }

        @Override
        public void run() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (onLine != null) {
                        onLine.accept(line);
                    }
                    synchronized (text) {
                        text.append(line).append('\n');
                        if (text.length() > maxChars) {
                            text.delete(0, text.length() - maxChars);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Stream closed by destroyForcibly() - expected on timeout.
            }
        }

        void awaitEnd() {
            try {
                join(Duration.ofSeconds(10).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        String text() {
            synchronized (text) {
                return text.toString();
            }
        }
    }
}
