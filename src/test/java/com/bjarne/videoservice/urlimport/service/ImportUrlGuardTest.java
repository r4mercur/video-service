package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.config.ImportProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The first-hop check (CLAUDE.md 9.9). Never touches real DNS: hostnames go through the stub
 * resolver, IP literals are parsed without a lookup.
 */
class ImportUrlGuardTest {

    private static final byte[] PUBLIC_IP = {93, (byte) 184, (byte) 216, 34};

    private final ImportUrlGuard guard = new ImportUrlGuard(properties(), ImportUrlGuardTest::resolve);

    @Test
    void acceptsPublicHttpsLink() {
        URI uri = guard.check("  https://video.example/watch?v=abc&list=xyz  ");

        assertThat(uri).hasToString("https://video.example/watch?v=abc&list=xyz");
    }

    @Test
    void acceptsPlainHttpOnPort80() {
        assertThat(guard.check("http://video.example:80/clip.mp4")).hasHost("video.example");
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///etc/passwd", "ftp://video.example/a.mp4", "javascript:alert(1)",
            "gopher://video.example/", "video.example/watch", "https:///nohost", "not a url"})
    void rejectsAnythingButHttpAndHttps(String url) {
        assertReason(url, ImportFailureReason.INVALID_URL);
    }

    @Test
    void rejectsEmbeddedCredentials() {
        assertReason("https://user:secret@video.example/watch", ImportFailureReason.INVALID_URL);
    }

    @Test
    void rejectsNonWebPorts() {
        assertReason("https://video.example:8443/watch", ImportFailureReason.INVALID_URL);
        assertReason("http://video.example:25/", ImportFailureReason.INVALID_URL);
    }

    @Test
    void rejectsBlankAndOverlongLinks() {
        assertReason("   ", ImportFailureReason.INVALID_URL);
        assertReason(null, ImportFailureReason.INVALID_URL);
        assertReason("https://video.example/" + "a".repeat(2100), ImportFailureReason.INVALID_URL);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1/", "http://10.1.2.3/", "http://172.20.0.5/", "http://192.168.1.1/",
            "http://169.254.169.254/latest/meta-data/", "http://100.64.0.1/", "http://0.0.0.0/",
            "http://224.0.0.1/", "http://[::1]/", "http://[fd00::1]/", "http://[fe80::1]/",
            "http://[::ffff:127.0.0.1]/", "http://[64:ff9b::a9fe:a9fe]/", "http://[2002:7f00:1::]/",
            "http://localhost/", "http://postgres/"})
    void rejectsInternalTargets(String url) {
        assertReason(url, ImportFailureReason.FORBIDDEN_TARGET);
    }

    /** One internal address among several is enough - yt-dlp may pick any of them. */
    @Test
    void rejectsHostWithAnyInternalAddress() {
        assertReason("https://split.example/watch", ImportFailureReason.FORBIDDEN_TARGET);
    }

    @Test
    void unresolvableHostIsTransientNotPermanent() {
        assertThatThrownBy(() -> guard.check("https://nowhere.example/watch"))
                .isInstanceOfSatisfying(ImportFailedException.class, e -> {
                    assertThat(e.reason()).isEqualTo(ImportFailureReason.NETWORK);
                    assertThat(e.isPermanent()).isFalse();
                });
    }

    private void assertReason(String url, ImportFailureReason reason) {
        assertThatThrownBy(() -> guard.check(url))
                .isInstanceOfSatisfying(ImportFailedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static InetAddress[] resolve(String host) throws UnknownHostException {
        return switch (host) {
            case "video.example" -> new InetAddress[]{InetAddress.getByAddress(host, PUBLIC_IP)};
            case "split.example" -> new InetAddress[]{InetAddress.getByAddress(host, PUBLIC_IP),
                    InetAddress.getByAddress(host, new byte[]{10, 0, 0, 7})};
            // What Docker's embedded DNS answers for a compose service name.
            case "postgres" -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{(byte) 172, 18, 0, 3})};
            case "localhost" -> new InetAddress[]{InetAddress.getByAddress(host, new byte[]{127, 0, 0, 1})};
            case "nowhere.example" -> throw new UnknownHostException(host);
            // IP literals - parsed, no lookup.
            default -> InetAddress.getAllByName(host);
        };
    }

    static ImportProperties properties() {
        return new ImportProperties(false, List.of("yt-dlp"), "deno", null, Duration.ofSeconds(30),
                Duration.ofMinutes(2), Duration.ofMinutes(90), 1080, 2048, 4);
    }
}
