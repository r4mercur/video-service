package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.catalog.entity.Video;
import com.bjarne.videoservice.catalog.entity.VideoStatus;
import com.bjarne.videoservice.catalog.repository.VideoRepository;
import com.bjarne.videoservice.config.ImportProperties;
import com.bjarne.videoservice.config.TranscodeProperties;
import com.bjarne.videoservice.config.UploadProperties;
import com.bjarne.videoservice.transcoding.service.MediaInfo;
import com.bjarne.videoservice.transcoding.service.MediaProbe;
import com.bjarne.videoservice.transcoding.service.MediaValidationException;
import com.bjarne.videoservice.transcoding.service.TranscodeProgressReporter;
import com.bjarne.videoservice.urlimport.storage.SourceObjectUploader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The work of a URL_IMPORT job (CLAUDE.md 9.9): metadata, download, check, upload to
 * source/{videoId}/. Like TranscodeService deliberately without @Transactional - a download can
 * take an hour - and without state transitions: TranscodeJobLifecycle records the outcome, called
 * by JobPoller. The only writes here are the progress updates.
 */
@Service
public class UrlImportJobService {

    private static final Logger log = LoggerFactory.getLogger(UrlImportJobService.class);

    // Progress budget: the download dominates, the source upload within the data centre is quick.
    private static final int METADATA_PERCENT = 3;
    private static final int DOWNLOAD_END_PERCENT = 90;
    private static final int CHECK_PERCENT = 92;

    private final VideoRepository videoRepository;
    private final ImportUrlGuard urlGuard;
    private final YtDlpRunner ytDlpRunner;
    private final ImportMetadataPolicy metadataPolicy;
    private final MediaProbe mediaProbe;
    private final SourceObjectUploader sourceUploader;
    private final TranscodeProgressReporter progressReporter;
    private final ImportMetrics metrics;
    private final ImportProperties importProperties;
    private final TranscodeProperties transcodeProperties;
    private final UploadProperties uploadProperties;
    private final ObjectMapper objectMapper;

    public UrlImportJobService(VideoRepository videoRepository,
                               ImportUrlGuard urlGuard,
                               YtDlpRunner ytDlpRunner,
                               ImportMetadataPolicy metadataPolicy,
                               MediaProbe mediaProbe,
                               SourceObjectUploader sourceUploader,
                               TranscodeProgressReporter progressReporter,
                               ImportMetrics metrics,
                               ImportProperties importProperties,
                               TranscodeProperties transcodeProperties,
                               UploadProperties uploadProperties,
                               ObjectMapper objectMapper) {
        this.videoRepository = videoRepository;
        this.urlGuard = urlGuard;
        this.ytDlpRunner = ytDlpRunner;
        this.metadataPolicy = metadataPolicy;
        this.mediaProbe = mediaProbe;
        this.sourceUploader = sourceUploader;
        this.progressReporter = progressReporter;
        this.metrics = metrics;
        this.importProperties = importProperties;
        this.transcodeProperties = transcodeProperties;
        this.uploadProperties = uploadProperties;
        this.objectMapper = objectMapper;
    }

    /**
     * @throws ImportFailedException for every expected failure; its permanence decides whether the
     *                               job is retried
     */
    public ImportOutcome process(UUID videoId, Long jobId) {
        String[] sourceKind = {null};
        try {
            ImportOutcome outcome = doProcess(videoId, jobId, sourceKind);
            metrics.recordAttempt("success", null, sourceKind[0]);
            return outcome;
        } catch (ImportFailedException e) {
            metrics.recordAttempt("failed", e.reason(), sourceKind[0]);
            throw e;
        } catch (RuntimeException e) {
            metrics.recordAttempt("failed", ImportFailureReason.UNKNOWN, sourceKind[0]);
            throw e;
        }
    }

    private ImportOutcome doProcess(UUID videoId, Long jobId, String[] sourceKind) {
        Video video = videoRepository.findById(videoId)
                .orElseThrow(() -> new IllegalStateException("Video not found: " + videoId));
        if (video.getStatus() != VideoStatus.IMPORTING) {
            throw new IllegalStateException("Video " + videoId + " is " + video.getStatus() + ", not IMPORTING");
        }
        // Checked again although the API did at creation time: DNS may have changed since.
        URI url = urlGuard.check(video.getSourceUrl());

        Path jobDir = transcodeProperties.workDirPath().resolve("import-" + videoId);
        ProgressThrottle progress = new ProgressThrottle(jobId);
        try {
            deleteRecursively(jobDir);
            Path downloadDir = Files.createDirectories(jobDir.resolve("download"));

            progress.report(1, "Fetching video information", true);
            String json = ytDlpRunner.fetchMetadataJson(url, importProperties.metadataTimeout());
            ImportMetadata metadata = parse(json);
            sourceKind[0] = metadata.sourceKind();
            metadataPolicy.validate(metadata);
            Path infoJson = jobDir.resolve("info.json");
            Files.writeString(infoJson, json);

            progress.report(METADATA_PERCENT, "Downloading", true);
            List<String> seenFormats = new ArrayList<>();
            int streams = Math.max(1, metadata.requestedFormatIds().size());
            Path file = ytDlpRunner.download(infoJson, downloadDir, metadataPolicy.maxSizeBytes(), update -> {
                // Video and audio are separate downloads one after the other; each reports 0-100 %
                // on its own. Position by order of appearance, like streamgrab's progress hook.
                if (!seenFormats.contains(update.formatId())) {
                    seenFormats.add(update.formatId());
                }
                int index = Math.min(seenFormats.indexOf(update.formatId()), streams - 1);
                update.fraction().ifPresent(fraction -> {
                    double overall = (index + fraction) / streams;
                    progress.report(METADATA_PERCENT + (int) Math.round((DOWNLOAD_END_PERCENT - METADATA_PERCENT) * overall),
                            "Downloading", false);
                });
            }, importProperties.downloadTimeout());

            progress.report(DOWNLOAD_END_PERCENT, "Checking the downloaded file", true);
            long size = Files.size(file);
            if (size > metadataPolicy.maxSizeBytes()) {
                throw metadataPolicy.tooLarge(size);
            }
            checkMedia(file);

            String key = "source/" + videoId + "/source" + extension(file);
            progress.report(CHECK_PERCENT, "Storing the source file", true);
            sourceUploader.upload(file, key, uploadProperties.partSizeBytes(), fraction ->
                    progress.report(CHECK_PERCENT + (int) Math.round((100 - CHECK_PERCENT) * fraction),
                            "Storing the source file", true));
            return new ImportOutcome(key, size);
        } catch (IOException e) {
            throw new ImportFailedException(ImportFailureReason.UNKNOWN, ImportFailureReason.UNKNOWN.defaultMessage(),
                    e.getMessage(), e);
        } finally {
            deleteRecursively(jobDir);
        }
    }

    private ImportMetadata parse(String json) {
        try {
            return ImportMetadata.from(objectMapper.readTree(json));
        } catch (JacksonException e) {
            throw new ImportFailedException(ImportFailureReason.UNKNOWN, ImportFailureReason.UNKNOWN.defaultMessage(),
                    "yt-dlp printed invalid JSON: " + e.getMessage(), e);
        }
    }

    /**
     * Same ffprobe validation as the transcode job (video track, 2 h, plausible resolution), plus
     * the container whitelist - an arbitrary site can deliver anything, including a text file in
     * HLS syntax. Done here so a bad file fails the import with a clear reason instead of becoming
     * a source object and failing later in TRANSCODE.
     */
    private void checkMedia(Path file) {
        MediaInfo info;
        try {
            info = mediaProbe.probe(file);
        } catch (MediaValidationException e) {
            // ffprobe could not read it, or the container is not on the whitelist. The message
            // carries the command line and tool output - log material, not admin material.
            throw new ImportFailedException(ImportFailureReason.INVALID_MEDIA,
                    ImportFailureReason.INVALID_MEDIA.defaultMessage(), e.getMessage(), e);
        }
        try {
            mediaProbe.validate(info);
        } catch (MediaValidationException e) {
            // validate()'s messages are short and meant to be read ("No video track found").
            throw new ImportFailedException(ImportFailureReason.INVALID_MEDIA,
                    "The downloaded file was rejected: " + firstLine(e.getMessage()), e.getMessage(), e);
        }
    }

    /** yt-dlp names the output after the container it chose (mp4, mkv, webm, ...). */
    private static String extension(Path file) {
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String extension = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        return extension.matches("[a-z0-9]{1,5}") ? "." + extension : "";
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "unknown reason";
        }
        int newline = message.indexOf('\n');
        String line = newline >= 0 ? message.substring(0, newline) : message;
        return line.length() > 200 ? line.substring(0, 200) : line;
    }

    private void deleteRecursively(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    log.warn("Could not delete temp file: {}", path, e);
                }
            });
        } catch (IOException e) {
            log.warn("Could not clean up temp directory: {}", directory, e);
        }
    }

    /**
     * yt-dlp prints several progress lines per second; each report is a DB write. Writes only
     * when the percentage moved and at most once per second, unless forced (step changes).
     */
    private final class ProgressThrottle {

        private final Long jobId;
        private int lastPercent = -1;
        private long lastWriteNanos;

        ProgressThrottle(Long jobId) {
            this.jobId = jobId;
        }

        synchronized void report(int percent, String step, boolean force) {
            if (jobId == null) {
                return;
            }
            long now = System.nanoTime();
            boolean due = percent != lastPercent && now - lastWriteNanos >= 1_000_000_000L;
            if (!force && !due) {
                return;
            }
            lastPercent = percent;
            lastWriteNanos = now;
            progressReporter.report(jobId, Math.min(100, Math.max(0, percent)), step);
        }
    }
}
