package com.bjarne.videoservice.transcoding.service;

import com.bjarne.videoservice.catalog.service.CacheMetadataBackfillService;
import com.bjarne.videoservice.catalog.service.VideoDeletionService;
import com.bjarne.videoservice.catalog.service.VisibilityMigrationService;
import com.bjarne.videoservice.transcoding.entity.JobType;
import com.bjarne.videoservice.urlimport.service.ImportFailedException;
import com.bjarne.videoservice.urlimport.service.ImportFailureReason;
import com.bjarne.videoservice.urlimport.service.ImportOutcome;
import com.bjarne.videoservice.urlimport.service.UrlImportJobService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Covers the dispatch added for CLAUDE.md 9.5: JobPoller reuses one poll loop for both job
 * types, routing TRANSCODE jobs to TranscodeService/recordSuccess as before, and
 * VISIBILITY_MIGRATION jobs to VisibilityMigrationService/recordMigrationSuccess instead -
 * never both for the same claimed job.
 */
@ExtendWith(MockitoExtension.class)
class JobPollerTest {

    @Mock
    private TranscodeJobLifecycle lifecycle;

    @Mock
    private TranscodeService transcodeService;

    @Mock
    private VisibilityMigrationService visibilityMigrationService;

    @Mock
    private CacheMetadataBackfillService cacheMetadataBackfillService;

    @Mock
    private VideoDeletionService videoDeletionService;

    @Mock
    private UrlImportJobService urlImportJobService;

    @Test
    void dispatchesDeletionJobToVideoDeletionServiceThenRemovesRow() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(6L, videoId, JobType.VIDEO_DELETION);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));

        newPoller().poll();

        var inOrder = inOrder(videoDeletionService, lifecycle);
        inOrder.verify(videoDeletionService).deleteStorage(videoId, 6L);
        inOrder.verify(lifecycle).recordDeletionSuccess(videoId);
        verifyNoInteractions(transcodeService, visibilityMigrationService, cacheMetadataBackfillService);
    }

    /** The row must outlive a failed storage cleanup - otherwise the remaining objects are orphaned. */
    @Test
    void deletionFailureRequeuesWithoutRemovingRow() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(7L, videoId, JobType.VIDEO_DELETION);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        doThrow(new RuntimeException("S3 delete timed out")).when(videoDeletionService).deleteStorage(videoId, 7L);

        newPoller().poll();

        verify(lifecycle).recordDeletionFailure(eq(7L), any());
        verify(lifecycle, never()).recordDeletionSuccess(any());
    }

    private JobPoller newPoller() {
        return new JobPoller(lifecycle, transcodeService, visibilityMigrationService, cacheMetadataBackfillService,
                videoDeletionService, urlImportJobService, new SimpleMeterRegistry());
    }

    @Test
    void dispatchesImportJobToUrlImportServiceThenQueuesTranscode() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(8L, videoId, JobType.URL_IMPORT);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(urlImportJobService.process(videoId, 8L))
                .thenReturn(new ImportOutcome("source/" + videoId + "/source.mp4", 1234L));

        newPoller().poll();

        verify(lifecycle).recordImportSuccess(8L, videoId, "source/" + videoId + "/source.mp4", 1234L);
        verifyNoInteractions(transcodeService, visibilityMigrationService, cacheMetadataBackfillService);
    }

    /** A playlist link will never become a video - no point burning retries on it. */
    @Test
    void permanentImportFailureFailsWithoutRetry() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(9L, videoId, JobType.URL_IMPORT);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(urlImportJobService.process(videoId, 9L))
                .thenThrow(new ImportFailedException(ImportFailureReason.PLAYLIST));

        newPoller().poll();

        verify(lifecycle).recordImportFailure(9L, videoId, ImportFailureReason.PLAYLIST.defaultMessage(), true);
        verify(lifecycle, never()).recordImportSuccess(anyLong(), any(), any(), anyLong());
    }

    /** Unexpected exceptions must not leak their message into last_error, which the admin sees. */
    @Test
    void unexpectedImportExceptionIsRetriedWithGenericMessage() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(10L, videoId, JobType.URL_IMPORT);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(urlImportJobService.process(videoId, 10L))
                .thenThrow(new IllegalStateException("/var/tmp/video-service-transcode/... internal detail"));

        newPoller().poll();

        verify(lifecycle).recordImportFailure(10L, videoId, ImportFailureReason.UNKNOWN.defaultMessage(), false);
    }

    @Test
    void dispatchesTranscodeJobToTranscodeService() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(1L, videoId, JobType.TRANSCODE);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        TranscodeOutcome outcome = new TranscodeOutcome(null, java.util.List.of(), false, false);
        when(transcodeService.process(videoId, 1L)).thenReturn(outcome);

        newPoller().poll();

        verify(transcodeService).process(videoId, 1L);
        verify(lifecycle).recordSuccess(1L, videoId, outcome);
        verifyNoInteractions(visibilityMigrationService);
    }

    @Test
    void dispatchesMigrationJobToVisibilityMigrationService() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(2L, videoId, JobType.VISIBILITY_MIGRATION);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(visibilityMigrationService.migrate(videoId, 2L)).thenReturn("private/" + videoId);

        newPoller().poll();

        verify(visibilityMigrationService).migrate(videoId, 2L);
        verify(lifecycle).recordMigrationSuccess(2L, videoId, "private/" + videoId);
        verifyNoInteractions(transcodeService);
    }

    @Test
    void migrationFailureRecordsTransientFailureNotVideoFailure() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(3L, videoId, JobType.VISIBILITY_MIGRATION);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(visibilityMigrationService.migrate(videoId, 3L)).thenThrow(new RuntimeException("S3 copy failed"));

        newPoller().poll();

        verify(lifecycle).recordMigrationTransientFailure(eq(3L), any());
        verify(lifecycle, never()).recordTransientFailure(anyLong(), any(), any());
    }

    @Test
    void dispatchesBackfillJobToCacheMetadataBackfillService() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(4L, videoId, JobType.CACHE_METADATA_BACKFILL);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(cacheMetadataBackfillService.backfill(videoId, 4L)).thenReturn(1056);

        newPoller().poll();

        verify(cacheMetadataBackfillService).backfill(videoId, 4L);
        verify(lifecycle).recordBackfillSuccess(4L);
        verifyNoInteractions(transcodeService, visibilityMigrationService);
    }

    /**
     * A failed backfill must leave the video alone - its objects still play, they just lack the
     * cache metadata. Marking the video FAILED over a metadata rewrite would take a working
     * video offline.
     */
    @Test
    void backfillFailureLeavesTheVideoUntouched() {
        UUID videoId = UUID.randomUUID();
        ClaimedJob job = new ClaimedJob(5L, videoId, JobType.CACHE_METADATA_BACKFILL);
        when(lifecycle.claimNext(any())).thenReturn(Optional.of(job));
        when(cacheMetadataBackfillService.backfill(videoId, 5L)).thenThrow(new RuntimeException("S3 copy failed"));

        newPoller().poll();

        verify(lifecycle).recordBackfillFailure(eq(5L), any());
        verify(lifecycle, never()).recordTransientFailure(anyLong(), any(), any());
    }
}
