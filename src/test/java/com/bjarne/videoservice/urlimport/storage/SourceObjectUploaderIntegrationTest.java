package com.bjarne.videoservice.urlimport.storage;

import com.bjarne.videoservice.config.S3Properties;
import com.bjarne.videoservice.support.AbstractS3IntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Server-side upload of an import source to Garage, single PUT and multipart (CLAUDE.md 9.1, 9.9). */
class SourceObjectUploaderIntegrationTest extends AbstractS3IntegrationTest {

    private static final long FIVE_MIB = 5L * 1024 * 1024;

    @Autowired
    private SourceObjectUploader uploader;

    @Autowired
    private S3Client s3Client;

    @Autowired
    private S3Properties s3Properties;

    /** Uniform 5 MiB parts plus a shorter last one - the shape every S3 implementation accepts. */
    @Test
    void largeFileGoesUpAsMultipartAndArrivesByteForByte(@TempDir Path tempDir) throws Exception {
        byte[] content = new byte[(int) (2 * FIVE_MIB + 123_457)];
        new Random(42).nextBytes(content);
        Path file = Files.write(tempDir.resolve("source.mp4"), content);
        String key = "source/" + UUID.randomUUID() + "/source.mp4";
        List<Double> progress = new ArrayList<>();

        uploader.upload(file, key, FIVE_MIB, progress::add);

        byte[] stored = s3Client.getObjectAsBytes(builder -> builder.bucket(s3Properties.bucket()).key(key)).asByteArray();
        assertThat(stored).isEqualTo(content);
        assertThat(progress).hasSize(3).last().isEqualTo(1.0);
    }

    @Test
    void smallFileGoesUpInOnePutWithTheSourceCachePolicy(@TempDir Path tempDir) throws Exception {
        Path file = Files.writeString(tempDir.resolve("source.mp4"), "tiny");
        String key = "source/" + UUID.randomUUID() + "/source.mp4";

        uploader.upload(file, key, FIVE_MIB, fraction -> { });

        var head = s3Client.headObject(builder -> builder.bucket(s3Properties.bucket()).key(key));
        assertThat(head.contentLength()).isEqualTo(4L);
        assertThat(head.cacheControl()).isEqualTo("no-store");
    }
}
