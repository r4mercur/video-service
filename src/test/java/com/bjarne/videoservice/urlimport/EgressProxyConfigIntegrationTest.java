package com.bjarne.videoservice.urlimport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The real egress-proxy/squid.conf in the real image (CLAUDE.md 9.9) - the SSRF guard itself, so
 * a typo in an ACL fails a test instead of silently opening the internal network to yt-dlp.
 *
 * <p>Every denial is checked against a positive control: a request Squid must let through. Without
 * it, a config that refuses <em>every</em> client would pass all the denial tests too. The control
 * uses an unresolvable host, so it works without internet access: allowed requests then fail at
 * DNS (5xx), refused ones are 403.
 */
class EgressProxyConfigIntegrationTest {

    private static final GenericContainer<?> SQUID = new GenericContainer<>("ubuntu/squid:6.6-24.04_edge")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("egress-proxy/squid.conf")), "/etc/squid/squid.conf")
            .withExposedPorts(3128)
            .waitingFor(Wait.forLogMessage(".*Accepting HTTP Socket connections.*", 1))
            .withStartupTimeout(Duration.ofMinutes(2));

    private static HttpClient client;

    @BeforeAll
    static void start() {
        SQUID.start();
        client = HttpClient.newBuilder()
                .proxy(ProxySelector.of(new InetSocketAddress(SQUID.getHost(), SQUID.getMappedPort(3128))))
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @AfterAll
    static void stop() {
        SQUID.stop();
    }

    @Test
    void positiveControlLetsAnExternalDestinationThrough() throws Exception {
        HttpResponse<String> response = send("http://unresolvable-host.invalid/");

        assertThat(response.statusCode()).isNotEqualTo(403);
        assertThat(response.headers().firstValue("X-Squid-Error")).hasValueSatisfying(
                error -> assertThat(error).doesNotStartWith("ERR_ACCESS_DENIED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://169.254.169.254/latest/meta-data/", // cloud metadata service
            "http://127.0.0.1/",
            "http://localhost/",                        // hostname - Squid resolves it itself
            "http://10.0.0.1/",
            "http://172.18.0.3/",                       // a Docker compose network
            "http://192.168.1.1/",
            "http://100.64.0.1/",
            "http://[::1]/",
            "http://203.0.113.1:8080/",                 // public, but not a web port
            "http://203.0.113.1:25/"})
    void refusesInternalAddressesAndNonWebPorts(String url) throws Exception {
        HttpResponse<String> response = send(url);

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().firstValue("X-Squid-Error")).hasValueSatisfying(
                error -> assertThat(error).startsWith("ERR_ACCESS_DENIED"));
    }

    /** HTTPS goes through CONNECT - the same rules must hold for tunnels. */
    @Test
    void refusesTunnelsToInternalAddresses() {
        assertThatThrownBy(() -> send("https://127.0.0.1/"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> send("https://169.254.169.254/"))
                .isInstanceOf(IOException.class);
    }

    private static HttpResponse<String> send(String url) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
