package com.bjarne.videoservice.urlimport.storage;

import com.bjarne.videoservice.config.S3BucketInitializer;
import com.bjarne.videoservice.config.S3Properties;
import com.bjarne.videoservice.shared.storage.CachePolicy;
import com.bjarne.videoservice.shared.storage.StorageContentType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;

/**
 * Puts a downloaded import source into object storage under source/{videoId}/ - the same place an
 * upload's CompleteMultipartUpload leaves it (CLAUDE.md 9.1, 9.9), so transcoding, the 30-day
 * retention and re-transcodes need no special case for imported videos.
 *
 * <p>Up to 3,000 MB is too much for one PutObject to be robust, so larger files go up as a
 * multipart upload from the server. Parts are uniform except the last (CLAUDE.md 9.1 warns that
 * providers disagree on anything else), and each part's body is re-opened from the file on every
 * SDK retry instead of being buffered in memory.
 */
@Component
public class SourceObjectUploader {

    private static final Logger log = LoggerFactory.getLogger(SourceObjectUploader.class);

    private final S3Client s3Client;
    private final S3Properties properties;
    private final S3BucketInitializer bucketInitializer;
    private final CachePolicy cachePolicy;
    private final StorageContentType contentType;

    public SourceObjectUploader(S3Client s3Client, S3Properties properties, S3BucketInitializer bucketInitializer,
                                CachePolicy cachePolicy, StorageContentType contentType) {
        this.s3Client = s3Client;
        this.properties = properties;
        this.bucketInitializer = bucketInitializer;
        this.cachePolicy = cachePolicy;
        this.contentType = contentType;
    }

    /**
     * @param partSizeBytes multipart part size - files up to this size go up in one PutObject
     * @param onProgress    0.0-1.0, after each part
     */
    public void upload(Path file, String key, long partSizeBytes, DoubleConsumer onProgress) {
        bucketInitializer.ensureReady();
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String mimeType = contentType.forKey(key);
        String cacheControl = cachePolicy.cacheControlFor(key);

        if (size <= partSizeBytes) {
            s3Client.putObject(builder -> builder.bucket(properties.bucket()).key(key)
                    .contentType(mimeType).cacheControl(cacheControl), RequestBody.fromFile(file));
            onProgress.accept(1.0);
            return;
        }

        String uploadId = s3Client.createMultipartUpload(builder -> builder.bucket(properties.bucket()).key(key)
                .contentType(mimeType).cacheControl(cacheControl)).uploadId();
        try {
            int partCount = (int) Math.ceilDiv(size, partSizeBytes);
            List<CompletedPart> parts = new ArrayList<>(partCount);
            for (int partNumber = 1; partNumber <= partCount; partNumber++) {
                long offset = (partNumber - 1) * partSizeBytes;
                long length = Math.min(partSizeBytes, size - offset);
                int currentPart = partNumber;
                UploadPartResponse response = s3Client.uploadPart(builder -> builder.bucket(properties.bucket())
                                .key(key).uploadId(uploadId).partNumber(currentPart).contentLength(length),
                        RequestBody.fromContentProvider(() -> openSlice(file, offset, length), length, mimeType));
                parts.add(CompletedPart.builder().partNumber(currentPart).eTag(response.eTag()).build());
                onProgress.accept((double) currentPart / partCount);
            }
            s3Client.completeMultipartUpload(builder -> builder.bucket(properties.bucket()).key(key)
                    .uploadId(uploadId).multipartUpload(upload -> upload.parts(parts)));
        } catch (RuntimeException e) {
            abortQuietly(key, uploadId);
            throw e;
        }
    }

    private void abortQuietly(String key, String uploadId) {
        try {
            s3Client.abortMultipartUpload(builder -> builder.bucket(properties.bucket()).key(key).uploadId(uploadId));
        } catch (RuntimeException e) {
            // The job is retried and starts a fresh upload; the orphaned parts cost storage until a
            // bucket lifecycle rule for incomplete uploads removes them.
            log.warn("Could not abort multipart upload {} for {}", uploadId, key, e);
        }
    }

    private static InputStream openSlice(Path file, long offset, long length) {
        try {
            FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
            channel.position(offset);
            return new LimitedInputStream(Channels.newInputStream(channel), length);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Reads at most {@code remaining} bytes of the underlying stream. */
    private static final class LimitedInputStream extends FilterInputStream {

        private long remaining;

        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = super.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int read = super.read(buffer, off, (int) Math.min(len, remaining));
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(Math.min(n, remaining));
            remaining -= skipped;
            return skipped;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(super.available(), remaining);
        }

        @Override
        public boolean markSupported() {
            return false;
        }
    }
}
