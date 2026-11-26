package com.bjarne.videoservice.urlimport.web;

import com.bjarne.videoservice.catalog.entity.Video;
import com.bjarne.videoservice.catalog.entity.VideoStatus;
import com.bjarne.videoservice.catalog.repository.CategoryRepository;
import com.bjarne.videoservice.catalog.repository.VideoRepository;
import com.bjarne.videoservice.identity.entity.Role;
import com.bjarne.videoservice.identity.entity.User;
import com.bjarne.videoservice.identity.repository.UserRepository;
import com.bjarne.videoservice.identity.service.JwtService;
import com.bjarne.videoservice.moderation.entity.AuditLogAction;
import com.bjarne.videoservice.moderation.repository.AuditLogRepository;
import com.bjarne.videoservice.support.AbstractPostgresIntegrationTest;
import com.bjarne.videoservice.support.FakeYtDlp;
import com.bjarne.videoservice.transcoding.entity.JobStatus;
import com.bjarne.videoservice.transcoding.entity.JobType;
import com.bjarne.videoservice.transcoding.repository.TranscodeJobRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Admin URL import API (CLAUDE.md 9.9) against FakeYtDlp. URLs use 203.0.113.0/24 (TEST-NET-3):
 * public as far as ImportUrlGuard is concerned, and IP literals need no DNS.
 */
@AutoConfigureMockMvc
@Transactional
class AdminImportControllerIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final Path ARGS_LOG = createArgsLog();
    private static final String CLIP_URL = "https://203.0.113.10/watch/clip";

    @DynamicPropertySource
    static void importProperties(DynamicPropertyRegistry registry) {
        registry.add("app.import.enabled", () -> "true");
        // Never contacted - FakeYtDlp ignores it - but required while enabled, and asserted below.
        registry.add("app.import.proxy-url", () -> "http://127.0.0.1:9");
        List<String> command = FakeYtDlp.command(null, ARGS_LOG);
        for (int i = 0; i < command.size(); i++) {
            String part = command.get(i);
            registry.add("app.import.yt-dlp-command[" + i + "]", () -> part);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private CategoryRepository categoryRepository;

    @Autowired
    private VideoRepository videoRepository;

    @Autowired
    private TranscodeJobRepository jobRepository;

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private JwtService jwtService;

    @Test
    void settingsTellTheFrontendWhetherImportIsOn() throws Exception {
        mockMvc.perform(get("/api/admin/imports/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));
        mockMvc.perform(get("/api/admin/imports/settings")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.USER)))
                .andExpect(status().isForbidden());
    }

    @Test
    void previewShowsWhatWouldBeImported() throws Exception {
        mockMvc.perform(get("/api/admin/imports/preview").param("url", CLIP_URL)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Fixture clip"))
                .andExpect(jsonPath("$.uploader").value("Fixture uploader"))
                .andExpect(jsonPath("$.siteName").value("203.0.113.10"))
                .andExpect(jsonPath("$.durationSeconds").value(2))
                .andExpect(jsonPath("$.height").value(240));
    }

    @Test
    void previewRejectsPlaylistsAndOverlongVideosWithReason() throws Exception {
        String admin = token(Role.ADMIN);
        mockMvc.perform(get("/api/admin/imports/preview").param("url", "https://203.0.113.10/playlist?list=x")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.reason").value("PLAYLIST"));
        mockMvc.perform(get("/api/admin/imports/preview").param("url", "https://203.0.113.10/watch/toolong")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.reason").value("TOO_LONG"));
    }

    /** The admin sees the classified message, never yt-dlp's raw stderr. */
    @Test
    void previewReportsABotCheckAsBlockedWithoutRawOutput() throws Exception {
        mockMvc.perform(get("/api/admin/imports/preview").param("url", "https://203.0.113.10/watch/bot")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN)))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.reason").value("BLOCKED"))
                .andExpect(jsonPath("$.detail").value(
                        "The site refused the download from this server (bot check or HTTP 403)."));
    }

    @Test
    void previewOfAnInternalAddressNeverReachesYtDlp() throws Exception {
        mockMvc.perform(get("/api/admin/imports/preview").param("url", "http://169.254.169.254/latest/meta-data/")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN)))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.reason").value("FORBIDDEN_TARGET"));

        assertThat(Files.readString(ARGS_LOG)).doesNotContain("169.254.169.254");
    }

    /** The SSRF-relevant options from YtDlpRunner reach the process (CLAUDE.md 9.9). */
    @Test
    void ytDlpRunsWithProxyNativeDownloaderAndProtocolFilter() throws Exception {
        String url = "https://203.0.113.10/watch/clip?check=" + UUID.randomUUID();
        mockMvc.perform(get("/api/admin/imports/preview").param("url", url)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN)))
                .andExpect(status().isOk());

        List<String> arguments = Files.readAllLines(ARGS_LOG).stream()
                .filter(line -> line.contains(url))
                .map(line -> Arrays.asList(line.split("\u001f")))
                .findFirst().orElseThrow();
        assertThat(arguments).containsSequence("--proxy", "http://127.0.0.1:9");
        assertThat(arguments).containsSequence("--downloader", "native");
        assertThat(arguments).contains("--ignore-config", "--no-plugin-dirs", "--no-playlist");
        assertThat(arguments.get(arguments.indexOf("--format") + 1)).contains("protocol~=");
        assertThat(arguments.subList(arguments.size() - 2, arguments.size())).containsExactly("--", url);
    }

    @Test
    void importEndpointsAreAdminOnly() throws Exception {
        String user = token(Role.USER);
        mockMvc.perform(get("/api/admin/imports/preview").param("url", CLIP_URL)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + user))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/admin/imports")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + user)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importJson(CLIP_URL, true)))
                .andExpect(status().isForbidden());
    }

    @Test
    void startCreatesAnImportingVideoWithJobAndAuditEntry() throws Exception {
        String admin = token(Role.ADMIN);
        String response = mockMvc.perform(post("/api/admin/imports")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importJson(CLIP_URL, true)))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        UUID videoId = UUID.fromString(JsonPath.read(response, "$.videoId"));

        Video video = videoRepository.findById(videoId).orElseThrow();
        assertThat(video.getStatus()).isEqualTo(VideoStatus.IMPORTING);
        assertThat(video.getSourceUrl()).isEqualTo(CLIP_URL);
        assertThat(video.getStoragePrefix()).isEqualTo("private/" + videoId);
        assertThat(jobRepository.existsByVideoIdAndTypeAndStatusIn(videoId, JobType.URL_IMPORT,
                List.of(JobStatus.PENDING))).isTrue();
        assertThat(auditLogRepository.findAll()).anyMatch(entry ->
                entry.getAction() == AuditLogAction.VIDEO_IMPORTED
                        && entry.getVideo().getId().equals(videoId)
                        && entry.getReason().equals(CLIP_URL));

        // The importing admin owns the video, so the regular status endpoint reports progress.
        mockMvc.perform(get("/api/videos/" + videoId + "/status")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IMPORTING"));
    }

    @Test
    void startRequiresTheRightsConfirmation() throws Exception {
        mockMvc.perform(post("/api/admin/imports")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importJson(CLIP_URL, false)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void startRejectsInternalAddressesWithoutCreatingAVideo() throws Exception {
        long videosBefore = videoRepository.count();

        mockMvc.perform(post("/api/admin/imports")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.ADMIN))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importJson("http://10.0.0.5/internal-admin", true)))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.reason").value("FORBIDDEN_TARGET"));

        assertThat(videoRepository.count()).isEqualTo(videosBefore);
    }

    /** A queued import has written nothing yet - deleting the video simply cancels it. */
    @Test
    void deletingAQueuedImportCancelsIt() throws Exception {
        String admin = token(Role.ADMIN);
        String response = mockMvc.perform(post("/api/admin/imports")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(importJson(CLIP_URL, true)))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        UUID videoId = UUID.fromString(JsonPath.read(response, "$.videoId"));

        mockMvc.perform(delete("/api/videos/" + videoId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isAccepted());

        assertThat(videoRepository.findById(videoId).orElseThrow().getStatus()).isEqualTo(VideoStatus.DELETING);
        assertThat(jobRepository.existsByVideoIdAndTypeAndStatusIn(videoId, JobType.URL_IMPORT,
                List.of(JobStatus.PENDING, JobStatus.RUNNING))).isFalse();
    }

    private String importJson(String url, boolean rightsConfirmed) {
        long categoryId = categoryRepository.findBySlug("gaming").orElseThrow().getId();
        return """
                {"sourceUrl": "%s", "title": "Imported clip", "description": "From a link",
                 "categoryId": %d, "visibility": "PRIVATE", "rightsConfirmed": %s}
                """.formatted(url, categoryId, rightsConfirmed);
    }

    private String token(Role role) {
        User user = userRepository.save(new User("import-" + UUID.randomUUID() + "@example.com",
                "import-" + UUID.randomUUID(), "irrelevant-hash"));
        user.setRole(role);
        userRepository.save(user);
        return jwtService.generateAccessToken(user);
    }

    private static Path createArgsLog() {
        try {
            return Files.createTempFile("fake-yt-dlp-args", ".log");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
