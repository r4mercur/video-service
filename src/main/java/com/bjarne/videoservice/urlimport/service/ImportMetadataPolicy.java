package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.config.UploadProperties;
import com.bjarne.videoservice.transcoding.service.MediaProbe;
import org.springframework.stereotype.Component;

/**
 * Rejects what the platform would refuse anyway (CLAUDE.md §1: 3,000 MB, 2 hours, no live
 * streams), before a single byte is downloaded. Fields the site doesn't report pass here - the
 * worker checks the downloaded file with ffprobe and the size limit afterwards.
 */
@Component
public class ImportMetadataPolicy {

    private static final long MEGABYTE = 1024L * 1024L;

    private final UploadProperties uploadProperties;

    public ImportMetadataPolicy(UploadProperties uploadProperties) {
        this.uploadProperties = uploadProperties;
    }

    public void validate(ImportMetadata metadata) {
        if (metadata.playlist()) {
            throw new ImportFailedException(ImportFailureReason.PLAYLIST);
        }
        if (metadata.live()) {
            throw new ImportFailedException(ImportFailureReason.LIVE);
        }
        if (metadata.durationSeconds() != null && metadata.durationSeconds() > MediaProbe.MAX_DURATION_SECONDS) {
            throw new ImportFailedException(ImportFailureReason.TOO_LONG);
        }
        if (metadata.knownSizeBytes() != null && metadata.knownSizeBytes() > uploadProperties.maxSizeBytes()) {
            throw tooLarge(metadata.knownSizeBytes());
        }
        if (metadata.requestedFormatIds().isEmpty()) {
            throw new ImportFailedException(ImportFailureReason.UNSUPPORTED);
        }
    }

    public ImportFailedException tooLarge(long actualBytes) {
        return new ImportFailedException(ImportFailureReason.TOO_LARGE,
                "The video is about %d MB, above the %d MB limit."
                        .formatted(actualBytes / MEGABYTE, uploadProperties.maxSizeBytes() / MEGABYTE));
    }

    public long maxSizeBytes() {
        return uploadProperties.maxSizeBytes();
    }
}
