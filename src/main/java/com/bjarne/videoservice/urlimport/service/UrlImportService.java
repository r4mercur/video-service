package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.catalog.entity.Category;
import com.bjarne.videoservice.catalog.entity.Video;
import com.bjarne.videoservice.catalog.entity.VideoStatus;
import com.bjarne.videoservice.catalog.repository.CategoryRepository;
import com.bjarne.videoservice.catalog.repository.VideoRepository;
import com.bjarne.videoservice.catalog.service.VideoSlugGenerator;
import com.bjarne.videoservice.catalog.service.VisibilityMigrationService;
import com.bjarne.videoservice.config.ImportProperties;
import com.bjarne.videoservice.identity.entity.User;
import com.bjarne.videoservice.identity.repository.UserRepository;
import com.bjarne.videoservice.moderation.entity.AuditLog;
import com.bjarne.videoservice.moderation.entity.AuditLogAction;
import com.bjarne.videoservice.moderation.repository.AuditLogRepository;
import com.bjarne.videoservice.shared.exceptions.NotFoundException;
import com.bjarne.videoservice.transcoding.entity.JobType;
import com.bjarne.videoservice.transcoding.entity.TranscodeJob;
import com.bjarne.videoservice.transcoding.repository.TranscodeJobRepository;
import com.bjarne.videoservice.urlimport.dto.ImportPreviewResponse;
import com.bjarne.videoservice.urlimport.dto.ImportSettingsResponse;
import com.bjarne.videoservice.urlimport.dto.ImportVideoRequest;
import com.bjarne.videoservice.urlimport.dto.ImportVideoResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Clock;
import java.util.UUID;

/**
 * The api side of URL imports (CLAUDE.md 9.9): preview and start. The download itself runs in the
 * worker (UrlImportJobService) - a request thread must never wait for it (§3.1).
 */
@Service
public class UrlImportService {

    private final ImportProperties properties;
    private final ImportUrlGuard urlGuard;
    private final YtDlpRunner ytDlpRunner;
    private final ImportMetadataPolicy metadataPolicy;
    private final ImportMetrics metrics;
    private final CategoryRepository categoryRepository;
    private final VideoRepository videoRepository;
    private final UserRepository userRepository;
    private final TranscodeJobRepository jobRepository;
    private final AuditLogRepository auditLogRepository;
    private final VideoSlugGenerator slugGenerator;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public UrlImportService(ImportProperties properties,
                            ImportUrlGuard urlGuard,
                            YtDlpRunner ytDlpRunner,
                            ImportMetadataPolicy metadataPolicy,
                            ImportMetrics metrics,
                            CategoryRepository categoryRepository,
                            VideoRepository videoRepository,
                            UserRepository userRepository,
                            TranscodeJobRepository jobRepository,
                            AuditLogRepository auditLogRepository,
                            VideoSlugGenerator slugGenerator,
                            ObjectMapper objectMapper,
                            Clock clock) {
        this.properties = properties;
        this.urlGuard = urlGuard;
        this.ytDlpRunner = ytDlpRunner;
        this.metadataPolicy = metadataPolicy;
        this.metrics = metrics;
        this.categoryRepository = categoryRepository;
        this.videoRepository = videoRepository;
        this.userRepository = userRepository;
        this.jobRepository = jobRepository;
        this.auditLogRepository = auditLogRepository;
        this.slugGenerator = slugGenerator;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public ImportSettingsResponse settings() {
        return new ImportSettingsResponse(properties.enabled());
    }

    /**
     * Runs {@code yt-dlp -J} in the request thread - a few seconds, bounded by
     * app.import.preview-timeout, acceptable for an admin-only endpoint - and applies the same
     * checks the worker applies before downloading.
     */
    public ImportPreviewResponse preview(String rawUrl) {
        requireEnabled();
        try {
            URI url = urlGuard.check(rawUrl);
            ImportMetadata metadata = ImportMetadata.from(
                    objectMapper.readTree(ytDlpRunner.fetchMetadataJson(url, properties.previewTimeout())));
            metadataPolicy.validate(metadata);
            metrics.recordPreview("ok", null);
            return ImportPreviewResponse.from(metadata);
        } catch (ImportFailedException e) {
            metrics.recordPreview(e.isPermanent() ? "rejected" : "failed", e.reason());
            throw e;
        } catch (JacksonException e) {
            metrics.recordPreview("failed", ImportFailureReason.UNKNOWN);
            throw new ImportFailedException(ImportFailureReason.UNKNOWN, ImportFailureReason.UNKNOWN.defaultMessage(),
                    e.getMessage(), e);
        }
    }

    /**
     * Creates the video in IMPORTING, queues the URL_IMPORT job and writes the audit entry - all in
     * one transaction, so there is never a video without its job or an import without its record.
     */
    @Transactional
    public ImportVideoResponse start(UUID adminUserId, ImportVideoRequest request) {
        requireEnabled();
        URI url = urlGuard.check(request.sourceUrl());
        Category category = categoryRepository.findById(request.categoryId())
                .filter(Category::isActive)
                .orElseThrow(() -> new NotFoundException("Category not found"));
        User admin = userRepository.getReferenceById(adminUserId);

        Video video = new Video(admin, category, request.title(), slugGenerator.uniqueSlug(request.title()),
                request.visibility());
        video.setDescription(request.description());
        video.setStatus(VideoStatus.IMPORTING);
        video.setSourceUrl(url.toString());
        videoRepository.save(video);
        video.setStoragePrefix(VisibilityMigrationService.prefixFor(request.visibility(), video.getId()));
        videoRepository.save(video);

        jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.URL_IMPORT));
        auditLogRepository.save(new AuditLog(admin, AuditLogAction.VIDEO_IMPORTED, video, null, url.toString()));
        metrics.recordStarted();
        return new ImportVideoResponse(video.getId());
    }

    private void requireEnabled() {
        if (!properties.enabled()) {
            throw new ImportDisabledException();
        }
    }
}
