package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.catalog.entity.Category;
import com.bjarne.videoservice.catalog.entity.Video;
import com.bjarne.videoservice.catalog.entity.VideoStatus;
import com.bjarne.videoservice.catalog.entity.Visibility;
import com.bjarne.videoservice.catalog.repository.CategoryRepository;
import com.bjarne.videoservice.catalog.repository.VideoRepository;
import com.bjarne.videoservice.config.S3Properties;
import com.bjarne.videoservice.identity.entity.User;
import com.bjarne.videoservice.identity.repository.UserRepository;
import com.bjarne.videoservice.support.AbstractS3IntegrationTest;
import com.bjarne.videoservice.support.FakeYtDlp;
import com.bjarne.videoservice.transcoding.entity.JobType;
import com.bjarne.videoservice.transcoding.entity.TranscodeJob;
import com.bjarne.videoservice.transcoding.repository.TranscodeJobRepository;
import com.bjarne.videoservice.transcoding.service.FfmpegRunner;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A URL_IMPORT job end to end except the network (CLAUDE.md 9.9): FakeYtDlp in place of yt-dlp,
 * real ffprobe for the media check, Garage for the source object. Tagged ffmpeg like the other
 * tests that need the binary.
 */
@Tag("ffmpeg")
class UrlImportJobIntegrationTest extends AbstractS3IntegrationTest {

    private static final Path FIXTURE = createFixture();

    @DynamicPropertySource
    static void importProperties(DynamicPropertyRegistry registry) {
        registry.add("app.import.enabled", () -> "true");
        registry.add("app.import.proxy-url", () -> "http://127.0.0.1:9");
        List<String> command = FakeYtDlp.command(FIXTURE, null);
        for (int i = 0; i < command.size(); i++) {
            String part = command.get(i);
            registry.add("app.import.yt-dlp-command[" + i + "]", () -> part);
        }
    }

    @Autowired
    private UrlImportJobService importJobService;

    @Autowired
    private VideoRepository videoRepository;

    @Autowired
    private CategoryRepository categoryRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private TranscodeJobRepository jobRepository;

    @Autowired
    private S3Client s3Client;

    @Autowired
    private S3Properties s3Properties;

    @Autowired
    private Clock clock;

    private final List<Long> createdJobIds = new ArrayList<>();

    /**
     * The jobs here are processed directly, never claimed or finished, so they stay PENDING - and
     * the Postgres container is shared by every test class (AbstractPostgresIntegrationTest).
     * Left behind, they would be claimed by e.g. TranscodeJobLifecycleTest.
     */
    @AfterEach
    void removeJobs() {
        jobRepository.deleteAllById(createdJobIds);
        createdJobIds.clear();
    }

    private TranscodeJob importJob(Video video) {
        TranscodeJob job = jobRepository.save(new TranscodeJob(video, clock.instant(), JobType.URL_IMPORT));
        createdJobIds.add(job.getId());
        return job;
    }

    @Test
    void downloadsChecksAndStoresTheSourceUnderSourcePrefix() throws IOException {
        Video video = seedImportingVideo("https://203.0.113.10/watch/clip");
        TranscodeJob job = importJob(video);

        ImportOutcome outcome = importJobService.process(video.getId(), job.getId());

        assertThat(outcome.sourceKey()).isEqualTo("source/" + video.getId() + "/source.mp4");
        assertThat(outcome.sizeBytes()).isEqualTo(Files.size(FIXTURE));
        long storedSize = s3Client.headObject(builder -> builder.bucket(s3Properties.bucket()).key(outcome.sourceKey()))
                .contentLength();
        assertThat(storedSize).isEqualTo(Files.size(FIXTURE));

        TranscodeJob reloaded = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(reloaded.getProgressPercent()).isEqualTo(100);
        assertThat(reloaded.getCurrentStep()).isEqualTo("Storing the source file");
    }

    /** An arbitrary site can deliver anything - a text file in HLS syntax must not become a source. */
    @Test
    void rejectsADownloadThatIsNotAVideo() {
        Video video = seedImportingVideo("https://203.0.113.10/watch/textfile");
        TranscodeJob job = importJob(video);

        assertThatThrownBy(() -> importJobService.process(video.getId(), job.getId()))
                .isInstanceOfSatisfying(ImportFailedException.class, e -> {
                    assertThat(e.reason()).isEqualTo(ImportFailureReason.INVALID_MEDIA);
                    assertThat(e.isPermanent()).isTrue();
                });
        assertNoSourceObject(video);
    }

    @Test
    void botCheckFailsBeforeAnythingIsDownloaded() {
        Video video = seedImportingVideo("https://203.0.113.10/watch/bot");
        TranscodeJob job = importJob(video);

        assertThatThrownBy(() -> importJobService.process(video.getId(), job.getId()))
                .isInstanceOfSatisfying(ImportFailedException.class,
                        e -> assertThat(e.reason()).isEqualTo(ImportFailureReason.BLOCKED));
        assertNoSourceObject(video);
    }

    private void assertNoSourceObject(Video video) {
        assertThatThrownBy(() -> s3Client.headObject(builder -> builder.bucket(s3Properties.bucket())
                .key("source/" + video.getId() + "/source.mp4")))
                .isInstanceOf(NoSuchKeyException.class);
    }

    private Video seedImportingVideo(String sourceUrl) {
        User admin = userRepository.save(new User("import-job-" + UUID.randomUUID() + "@example.com",
                "import-job-" + UUID.randomUUID(), "irrelevant-hash"));
        Category category = categoryRepository.findBySlug("gaming").orElseThrow();
        Video video = new Video(admin, category, "Imported", "imported-" + UUID.randomUUID(), Visibility.PUBLIC);
        video.setStatus(VideoStatus.IMPORTING);
        video.setSourceUrl(sourceUrl);
        videoRepository.save(video);
        video.setStoragePrefix("public/" + video.getId());
        return videoRepository.save(video);
    }

    private static Path createFixture() {
        try {
            Path file = Files.createTempDirectory("url-import-fixture").resolve("clip.mp4");
            new FfmpegRunner().run(List.of("ffmpeg", "-y",
                    "-f", "lavfi", "-i", "testsrc=duration=2:size=320x240:rate=10",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
                    "-shortest", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-c:a", "aac",
                    file.toString()), Duration.ofSeconds(30));
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
