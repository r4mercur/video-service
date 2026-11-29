package com.bjarne.videoservice.transcoding.service;

import com.bjarne.videoservice.catalog.entity.*;
import com.bjarne.videoservice.catalog.repository.CategoryRepository;
import com.bjarne.videoservice.catalog.repository.VideoRepository;
import com.bjarne.videoservice.identity.entity.User;
import com.bjarne.videoservice.identity.repository.UserRepository;
import com.bjarne.videoservice.support.AbstractPostgresIntegrationTest;
import com.bjarne.videoservice.transcoding.entity.JobStatus;
import com.bjarne.videoservice.transcoding.entity.JobType;
import com.bjarne.videoservice.transcoding.entity.TranscodeJob;
import com.bjarne.videoservice.transcoding.repository.TranscodeJobRepository;
import com.bjarne.videoservice.transcoding.repository.VideoRenditionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TranscodeJobLifecycleTest extends AbstractPostgresIntegrationTest {

    @Autowired
    private TranscodeJobLifecycle lifecycle;

    @Autowired
    private TranscodeJobRepository jobRepository;

    @Autowired
    private VideoRepository videoRepository;

    @Autowired
    private VideoRenditionRepository videoRenditionRepository;

    @Autowired
    private CategoryRepository categoryRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private Clock clock;

    @Test
    void claimNextClaimsOldestPendingAndMarksRunning() {
        Video video = seedVideo();
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant().minusSeconds(5)));

        Optional<ClaimedJob> claimed = lifecycle.claimNext("worker-1");

        assertThat(claimed).isPresent();
        assertThat(claimed.get().jobId()).isEqualTo(job.getId());
        assertThat(claimed.get().videoId()).isEqualTo(video.getId());
        assertThat(claimed.get().type()).isEqualTo(JobType.TRANSCODE);

        TranscodeJob reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.RUNNING);
        assertThat(reloaded.getAttempts()).isEqualTo(1);
        assertThat(reloaded.getLockedBy()).isEqualTo("worker-1");
    }

    @Test
    void claimNextPrefersDeletionOverOlderJobs() {
        TranscodeJob olderTranscode = jobRepository.save(new TranscodeJob(seedVideo(), clock.instant().minusSeconds(60)));
        TranscodeJob newerDeletion = jobRepository.save(
                new TranscodeJob(seedVideo(), clock.instant().minusSeconds(5), JobType.VIDEO_DELETION));

        Optional<ClaimedJob> claimed = lifecycle.claimNext("worker-1");

        assertThat(claimed).isPresent();
        assertThat(claimed.get().jobId()).isEqualTo(newerDeletion.getId());
        assertThat(claimed.get().type()).isEqualTo(JobType.VIDEO_DELETION);

        // Cleanup, see comment on requeueForRetranscodeResetsVideoAndInsertsFreshPendingJob.
        jobRepository.deleteAllById(List.of(olderTranscode.getId(), newerDeletion.getId()));
    }

    @Test
    void recordDeletionSuccessRemovesVideoAndItsJobs() {
        Video video = seedVideo();
        video.setStatus(VideoStatus.DELETING);
        videoRepository.save(video);
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.VIDEO_DELETION));

        lifecycle.recordDeletionSuccess(video.getId());

        assertThat(videoRepository.findById(video.getId())).isEmpty();
        assertThat(jobRepository.findById(job.getId())).isEmpty();
    }

    @Test
    void recordDeletionFailureRequeuesAndKeepsVideoDeleting() {
        Video video = seedVideo();
        video.setStatus(VideoStatus.DELETING);
        videoRepository.save(video);
        TranscodeJob job = new TranscodeJob(video, clock.instant(), JobType.VIDEO_DELETION);
        job.setAttempts(1);
        job.setMaxAttempts(10);
        jobRepository.save(job);

        lifecycle.recordDeletionFailure(job.getId(), "S3 delete timed out");

        TranscodeJob reloadedJob = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloadedJob.getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(reloadedJob.getScheduledAt()).isAfter(clock.instant());
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.DELETING);

        // Cleanup, see comment on requeueForRetranscodeResetsVideoAndInsertsFreshPendingJob.
        jobRepository.delete(reloadedJob);
    }

    @Test
    void claimNextReturnsEmptyWhenNothingPending() {
        assertThat(lifecycle.claimNext("worker-1")).isEmpty();
    }

    @Test
    void claimNextSkipsRowLockedByAnotherOpenTransaction() throws Exception {
        Video videoA = seedVideo();
        Video videoB = seedVideo();
        jobRepository.save(new TranscodeJob(videoA, clock.instant().minusSeconds(10)));
        jobRepository.save(new TranscodeJob(videoB, clock.instant().minusSeconds(5)));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch holderReady = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);

        Future<UUID> holderFuture = executor.submit(() -> {
            TransactionTemplate template = new TransactionTemplate(transactionManager);
            return template.execute(status -> {
                UUID lockedVideoId = jobRepository
                        .findClaimable(JobStatus.PENDING, clock.instant(), org.springframework.data.domain.PageRequest.of(0, 1))
                        .get(0).getVideo().getId();
                holderReady.countDown();
                try {
                    releaseHolder.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return lockedVideoId;
            });
        });

        assertThat(holderReady.await(5, TimeUnit.SECONDS)).isTrue();
        Optional<ClaimedJob> claimedByOther = lifecycle.claimNext("worker-2");
        releaseHolder.countDown();
        UUID lockedVideoId = holderFuture.get(5, TimeUnit.SECONDS);
        executor.shutdown();

        assertThat(claimedByOther).isPresent();
        assertThat(lockedVideoId).isEqualTo(videoA.getId());
        assertThat(claimedByOther.get().videoId()).isNotEqualTo(lockedVideoId);
        assertThat(claimedByOther.get().videoId()).isEqualTo(videoB.getId());
    }

    @Test
    void reclaimStaleRequeuesRunningJobPastTimeout() {
        Video video = seedVideo();
        TranscodeJob job = new TranscodeJob(video, clock.instant());
        job.setStatus(JobStatus.RUNNING);
        job.setLockedAt(clock.instant().minus(3, ChronoUnit.HOURS));
        job.setLockedBy("dead-worker");
        job.setAttempts(1);
        jobRepository.save(job);

        lifecycle.reclaimStale();

        TranscodeJob reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(reloaded.getLockedBy()).isNull();

        Video reloadedVideo = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloadedVideo.getStatus()).isNotEqualTo(VideoStatus.FAILED);
    }

    @Test
    void reclaimStaleMarksFailedWhenAttemptsExhausted() {
        Video video = seedVideo();
        TranscodeJob job = new TranscodeJob(video, clock.instant());
        job.setStatus(JobStatus.RUNNING);
        job.setLockedAt(clock.instant().minus(3, ChronoUnit.HOURS));
        job.setAttempts(3);
        job.setMaxAttempts(3);
        jobRepository.save(job);

        lifecycle.reclaimStale();

        TranscodeJob reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.FAILED);

        Video reloadedVideo = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloadedVideo.getStatus()).isEqualTo(VideoStatus.FAILED);
    }

    @Test
    void recordSuccessUpdatesVideoAndInsertsRenditions() {
        Video video = seedVideo();
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant()));
        MediaInfo info = new MediaInfo(true, true, 42.0, 1280, 720, "h264", "High", "aac");
        PackagedRendition rendition = new PackagedRendition(720, 1280, 2500,
                java.nio.file.Path.of("irrelevant"), 12345L);
        TranscodeOutcome outcome = new TranscodeOutcome(info, List.of(rendition), true, true);

        lifecycle.recordSuccess(job.getId(), video.getId(), outcome);

        Video reloaded = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(VideoStatus.READY);
        assertThat(reloaded.getWidth()).isEqualTo(1280);
        assertThat(reloaded.getHeight()).isEqualTo(720);
        assertThat(reloaded.getDurationSeconds()).isEqualTo(42);
        assertThat(reloaded.getPlaylistKey()).isEqualTo(reloaded.getStoragePrefix() + "/master.m3u8");
        assertThat(reloaded.getThumbnailKey()).isNotNull();
        assertThat(reloaded.getSpriteSheetKey()).isNotNull();
        assertThat(reloaded.getPublishedAt()).isNotNull();

        assertThat(videoRenditionRepository.findAll()).anySatisfy(r -> assertThat(r.getHeight()).isEqualTo(720));

        TranscodeJob reloadedJob = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloadedJob.getStatus()).isEqualTo(JobStatus.DONE);
    }

    @Test
    void recordSuccessDoesNotOverwriteCustomThumbnail() {
        Video video = seedVideo();
        String customKey = video.getStoragePrefix() + "/thumbnail_custom.jpg";
        video.setThumbnailKey(customKey);
        video.setHasCustomThumbnail(true);
        videoRepository.save(video);
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant()));
        MediaInfo info = new MediaInfo(true, true, 42.0, 1280, 720, "h264", "High", "aac");
        PackagedRendition rendition = new PackagedRendition(720, 1280, 2500,
                java.nio.file.Path.of("irrelevant"), 12345L);
        TranscodeOutcome outcome = new TranscodeOutcome(info, List.of(rendition), true, true);

        lifecycle.recordSuccess(job.getId(), video.getId(), outcome);

        Video reloaded = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloaded.getThumbnailKey()).isEqualTo(customKey);
        assertThat(reloaded.isHasCustomThumbnail()).isTrue();
    }

    @Test
    void recordValidationFailureFailsImmediatelyRegardlessOfAttempts() {
        Video video = seedVideo();
        TranscodeJob job = new TranscodeJob(video, clock.instant());
        job.setAttempts(1);
        job.setMaxAttempts(3);
        jobRepository.save(job);

        lifecycle.recordValidationFailure(job.getId(), video.getId(), "no video track");

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.FAILED);
    }

    @Test
    void recordTransientFailureReschedulesWithBackoffWhenAttemptsRemain() {
        Video video = seedVideo();
        TranscodeJob job = new TranscodeJob(video, clock.instant());
        job.setAttempts(1);
        job.setMaxAttempts(3);
        jobRepository.save(job);

        lifecycle.recordTransientFailure(job.getId(), video.getId(), "ffmpeg crashed");

        TranscodeJob reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(reloaded.getScheduledAt()).isAfter(clock.instant());
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus())
                .isNotEqualTo(VideoStatus.FAILED);
    }

    @Test
    void recordTransientFailureFailsVideoWhenAttemptsExhausted() {
        Video video = seedVideo();
        TranscodeJob job = new TranscodeJob(video, clock.instant());
        job.setAttempts(3);
        job.setMaxAttempts(3);
        jobRepository.save(job);

        lifecycle.recordTransientFailure(job.getId(), video.getId(), "ffmpeg crashed");

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.FAILED);
    }

    @Test
    void recordMigrationSuccessFlipsVisibilityRewritesKeysAndPublishesOnFirstPublic() {
        Video video = seedVideo();
        video.setVisibility(Visibility.PRIVATE);
        video.setStoragePrefix("private/" + video.getId());
        video.setPlaylistKey(video.getStoragePrefix() + "/master.m3u8");
        video.setThumbnailKey(video.getStoragePrefix() + "/thumbnail.jpg");
        video.setVisibilityTarget(Visibility.PUBLIC);
        videoRepository.save(video);
        videoRenditionRepository.save(new VideoRendition(video, 720, 2500,
                video.getStoragePrefix() + "/720p/playlist.m3u8", 12345L));
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.VISIBILITY_MIGRATION));

        String newPrefix = "public/" + video.getId();
        lifecycle.recordMigrationSuccess(job.getId(), video.getId(), newPrefix);

        Video reloaded = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloaded.getVisibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(reloaded.getVisibilityTarget()).isNull();
        assertThat(reloaded.getStoragePrefix()).isEqualTo(newPrefix);
        assertThat(reloaded.getPlaylistKey()).isEqualTo(newPrefix + "/master.m3u8");
        assertThat(reloaded.getThumbnailKey()).isEqualTo(newPrefix + "/thumbnail.jpg");
        assertThat(reloaded.getPublishedAt()).isNotNull();

        assertThat(videoRenditionRepository.findByVideoId(video.getId()))
                .anySatisfy(r -> assertThat(r.getPlaylistKey()).isEqualTo(newPrefix + "/720p/playlist.m3u8"));

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
    }

    @Test
    void recordMigrationSuccessDoesNotOverwriteAlreadyPublishedAt() {
        Video video = seedVideo();
        // Truncated to microseconds: Postgres TIMESTAMPTZ has microsecond precision, Instant has
        // nanosecond precision - without this the round-trip through the DB rounds the value and
        // an exact isEqualTo below flakes on the last digit.
        var originalPublishedAt = clock.instant().minusSeconds(3600).truncatedTo(ChronoUnit.MICROS);
        video.setPublishedAt(originalPublishedAt);
        video.setVisibility(Visibility.PRIVATE);
        video.setStoragePrefix("private/" + video.getId());
        video.setVisibilityTarget(Visibility.PUBLIC);
        videoRepository.save(video);
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.VISIBILITY_MIGRATION));

        lifecycle.recordMigrationSuccess(job.getId(), video.getId(), "public/" + video.getId());

        assertThat(videoRepository.findById(video.getId()).orElseThrow().getPublishedAt())
                .isEqualTo(originalPublishedAt);
    }

    @Test
    void recordMigrationTransientFailureReschedulesWithoutTouchingVideo() {
        Video video = seedVideo();
        video.setVisibilityTarget(Visibility.PRIVATE);
        videoRepository.save(video);
        TranscodeJob job = new TranscodeJob(video, clock.instant(), JobType.VISIBILITY_MIGRATION);
        job.setAttempts(1);
        job.setMaxAttempts(3);
        jobRepository.save(job);

        lifecycle.recordMigrationTransientFailure(job.getId(), "S3 copy failed");

        TranscodeJob reloadedJob = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloadedJob.getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(reloadedJob.getScheduledAt()).isAfter(clock.instant());

        Video reloadedVideo = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloadedVideo.getStatus()).isNotEqualTo(VideoStatus.FAILED);
        assertThat(reloadedVideo.getVisibility()).isEqualTo(video.getVisibility());

        // Cleanup, see comment on requeueForRetranscodeResetsVideoAndInsertsFreshPendingJob.
        jobRepository.delete(reloadedJob);
    }

    @Test
    void recordMigrationTransientFailureExhaustedLeavesVideoUnaffected() {
        Video video = seedVideo();
        video.setVisibilityTarget(Visibility.PRIVATE);
        videoRepository.save(video);
        TranscodeJob job = new TranscodeJob(video, clock.instant(), JobType.VISIBILITY_MIGRATION);
        job.setAttempts(3);
        job.setMaxAttempts(3);
        jobRepository.save(job);

        lifecycle.recordMigrationTransientFailure(job.getId(), "S3 copy failed");

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.FAILED);

        Video reloadedVideo = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloadedVideo.getStatus()).isNotEqualTo(VideoStatus.FAILED);
        assertThat(reloadedVideo.getVisibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(reloadedVideo.getVisibilityTarget()).isEqualTo(Visibility.PRIVATE);
    }

    @Test
    void requeueForRetranscodeResetsVideoAndInsertsFreshPendingJob() {
        Video video = seedVideo();
        TranscodeJob oldJob = jobRepository.save(new TranscodeJob(video, clock.instant()));
        oldJob.setStatus(JobStatus.DONE);
        jobRepository.save(oldJob);
        video.setStatus(VideoStatus.READY);
        videoRepository.save(video);
        videoRenditionRepository.save(new VideoRendition(video, 720, 2500,
                video.getStoragePrefix() + "/720p/playlist.m3u8", 12345L));

        lifecycle.requeueForRetranscode(video.getId());

        Video reloaded = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(VideoStatus.PROCESSING);
        assertThat(videoRenditionRepository.findByVideoId(video.getId())).isEmpty();

        List<TranscodeJob> jobs = jobRepository.findAll().stream()
                .filter(j -> j.getVideo().getId().equals(video.getId())).toList();
        assertThat(jobs).hasSize(2);
        assertThat(jobs).anySatisfy(j -> assertThat(j.getStatus()).isEqualTo(JobStatus.PENDING));

        // Cleanup: otherwise claimNextReturnsEmptyWhenNothingPending would see the PENDING job
        // deliberately left open here, since this shared DB isn't rolled back between tests
        // (see AbstractPostgresIntegrationTest).
        jobRepository.deleteAll(jobs);
    }

    @Test
    void requeueForRetranscodeRejectsWhenJobAlreadyPending() {
        Video video = seedVideo();
        TranscodeJob pendingJob = jobRepository.save(new TranscodeJob(video, clock.instant()));

        assertThatThrownBy(() -> lifecycle.requeueForRetranscode(video.getId()))
                .isInstanceOf(com.bjarne.videoservice.shared.exceptions.ConflictException.class);

        // Cleanup, see comment above.
        jobRepository.delete(pendingJob);
    }

    @Test
    void requeueForRetranscodeRejectsWhenUploadNeverCompleted() {
        User user = userRepository.save(new User("no-source-" + UUID.randomUUID() + "@example.com",
                "no-source-" + UUID.randomUUID(), "irrelevant-hash"));
        Category category = categoryRepository.findBySlug("gaming").orElseThrow();
        Video video = new Video(user, category, "No Source", "no-source-" + UUID.randomUUID(), Visibility.PUBLIC);
        videoRepository.save(video);

        assertThatThrownBy(() -> lifecycle.requeueForRetranscode(video.getId()))
                .isInstanceOf(com.bjarne.videoservice.shared.exceptions.ConflictException.class);
    }

    @Test
    void recordImportSuccessHandsTheVideoOverToTranscoding() {
        Video video = seedImportingVideo();
        TranscodeJob importJob = jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.URL_IMPORT));

        lifecycle.recordImportSuccess(importJob.getId(), video.getId(), "source/" + video.getId() + "/source.mp4", 4242L);

        assertThat(jobRepository.findById(importJob.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.DONE);
        Video reloaded = videoRepository.findById(video.getId()).orElseThrow();
        assertThat(reloaded.getStatus()).isEqualTo(VideoStatus.PROCESSING);
        assertThat(reloaded.getSourceKey()).isEqualTo("source/" + video.getId() + "/source.mp4");
        assertThat(reloaded.getSizeBytes()).isEqualTo(4242L);
        assertThat(jobRepository.existsByVideoIdAndTypeAndStatusIn(video.getId(), JobType.TRANSCODE,
                List.of(JobStatus.PENDING))).isTrue();

        // Cleanup: the queued TRANSCODE job would be claimed by claimNextReturnsEmptyWhenNothingPending
        // (shared DB, no rollback - see AbstractPostgresIntegrationTest).
        jobRepository.deleteAll(jobRepository.findAll().stream()
                .filter(job -> job.getVideo().getId().equals(video.getId()))
                .toList());
    }

    @Test
    void permanentImportFailureFailsTheVideoWithoutRetry() {
        Video video = seedImportingVideo();
        TranscodeJob importJob = new TranscodeJob(video, clock.instant(), JobType.URL_IMPORT);
        importJob.setAttempts(1);
        importJob = jobRepository.save(importJob);

        lifecycle.recordImportFailure(importJob.getId(), video.getId(), "This link is a playlist", true);

        TranscodeJob reloadedJob = jobRepository.findById(importJob.getId()).orElseThrow();
        assertThat(reloadedJob.getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(reloadedJob.getLastError()).isEqualTo("This link is a playlist");
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.FAILED);
    }

    @Test
    void transientImportFailureIsRetriedUntilExhausted() {
        Video video = seedImportingVideo();
        TranscodeJob importJob = new TranscodeJob(video, clock.instant(), JobType.URL_IMPORT);
        importJob.setAttempts(1);
        importJob = jobRepository.save(importJob);

        lifecycle.recordImportFailure(importJob.getId(), video.getId(), "The site could not be reached.", false);

        assertThat(jobRepository.findById(importJob.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.PENDING);
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.IMPORTING);

        TranscodeJob exhausted = jobRepository.findById(importJob.getId()).orElseThrow();
        exhausted.setAttempts(exhausted.getMaxAttempts());
        jobRepository.save(exhausted);

        lifecycle.recordImportFailure(importJob.getId(), video.getId(), "The site could not be reached.", false);

        assertThat(jobRepository.findById(importJob.getId()).orElseThrow().getStatus()).isEqualTo(JobStatus.FAILED);
        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.FAILED);
    }

    /** CLAUDE.md 9.7: a DELETING video never returns to a visible status, FAILED included. */
    @Test
    void importFailureLeavesADeletingVideoAlone() {
        Video video = seedImportingVideo();
        video.setStatus(VideoStatus.DELETING);
        videoRepository.save(video);
        TranscodeJob importJob = jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.URL_IMPORT));

        lifecycle.recordImportFailure(importJob.getId(), video.getId(), "gone", true);

        assertThat(videoRepository.findById(video.getId()).orElseThrow().getStatus()).isEqualTo(VideoStatus.DELETING);
    }

    private Video seedImportingVideo() {
        Video video = seedVideo();
        video.setSourceKey(null);
        video.setStatus(VideoStatus.IMPORTING);
        video.setSourceUrl("https://203.0.113.10/watch/fixture");
        return videoRepository.save(video);
    }

    private Video seedVideo() {
        User user = userRepository.save(new User("lifecycle-" + UUID.randomUUID() + "@example.com",
                "lifecycle-" + UUID.randomUUID(), "irrelevant-hash"));
        Category category = categoryRepository.findBySlug("gaming").orElseThrow();
        Video video = new Video(user, category, "Lifecycle Test", "lifecycle-" + UUID.randomUUID(), Visibility.PUBLIC);
        videoRepository.save(video);
        video.setStoragePrefix("public/" + video.getId());
        video.setSourceKey(video.getStoragePrefix() + "/source.mp4");
        return videoRepository.save(video);
    }
}
