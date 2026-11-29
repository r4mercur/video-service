package com.bjarne.videoservice.shared;

import com.bjarne.videoservice.config.RateLimitProperties;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * In-process rate limiting (bucket4j + Caffeine) - no Redis, analogous to the PlaylistObjectStore
 * decision in AP6: with a single API instance a shared cache brings no benefit, just extra
 * infra. One bucket per key (IP for login/register, user ID for reports); Caffeine evicts
 * inactive buckets itself after twice the refill period.
 */
@Component
public class RateLimiter {

    private final RateLimitProperties.Limit loginLimit;
    private final RateLimitProperties.Limit registerLimit;
    private final RateLimitProperties.Limit reportLimit;
    private final RateLimitProperties.Limit reportAnonymousLimit;
    private final RateLimitProperties.Limit playbackTelemetryLimit;
    private final RateLimitProperties.Limit avatarUploadLimit;

    private final Cache<String, Bucket> loginBuckets;
    private final Cache<String, Bucket> registerBuckets;
    private final Cache<String, Bucket> reportBuckets;
    private final Cache<String, Bucket> reportAnonymousBuckets;
    private final Cache<String, Bucket> playbackTelemetryBuckets;
    private final Cache<String, Bucket> avatarUploadBuckets;

    private final Counter loginRejections;
    private final Counter registerRejections;
    private final Counter reportRejections;
    private final Counter reportAnonymousRejections;
    private final Counter playbackTelemetryRejections;
    private final Counter avatarUploadRejections;

    public RateLimiter(RateLimitProperties properties, MeterRegistry meterRegistry) {
        this.loginLimit = properties.login();
        this.registerLimit = properties.register();
        this.reportLimit = properties.report();
        this.reportAnonymousLimit = properties.reportAnonymous();
        this.playbackTelemetryLimit = properties.playbackTelemetry();
        this.avatarUploadLimit = properties.avatarUpload();
        this.loginBuckets = buildCache(loginLimit);
        this.registerBuckets = buildCache(registerLimit);
        this.reportBuckets = buildCache(reportLimit);
        this.reportAnonymousBuckets = buildCache(reportAnonymousLimit);
        this.playbackTelemetryBuckets = buildCache(playbackTelemetryLimit);
        this.avatarUploadBuckets = buildCache(avatarUploadLimit);
        this.loginRejections = rejectionCounter(meterRegistry, "login");
        this.registerRejections = rejectionCounter(meterRegistry, "register");
        this.reportRejections = rejectionCounter(meterRegistry, "report");
        this.reportAnonymousRejections = rejectionCounter(meterRegistry, "report_anonymous");
        this.playbackTelemetryRejections = rejectionCounter(meterRegistry, "playback_telemetry");
        this.avatarUploadRejections = rejectionCounter(meterRegistry, "avatar_upload");
    }

    public boolean tryConsumeLogin(String ip) {
        return tryConsume(loginBuckets, ip, loginLimit, loginRejections);
    }

    public boolean tryConsumeRegister(String ip) {
        return tryConsume(registerBuckets, ip, registerLimit, registerRejections);
    }

    public boolean tryConsumeReport(String userId) {
        return tryConsume(reportBuckets, userId, reportLimit, reportRejections);
    }

    public boolean tryConsumeReportAnonymous(String ip) {
        return tryConsume(reportAnonymousBuckets, ip, reportAnonymousLimit, reportAnonymousRejections);
    }

    /**
     * Keyed by IP: playback telemetry is accepted from anonymous viewers, because watching needs
     * no account (CLAUDE.md 1) and telemetry from logged-out viewers is exactly as valuable.
     */
    public boolean tryConsumePlaybackTelemetry(String ip) {
        return tryConsume(playbackTelemetryBuckets, ip, playbackTelemetryLimit, playbackTelemetryRejections);
    }

    /** Keyed by user ID: uploading a profile photo always requires an account. */
    public boolean tryConsumeAvatarUpload(String userId) {
        return tryConsume(avatarUploadBuckets, userId, avatarUploadLimit, avatarUploadRejections);
    }

    private boolean tryConsume(Cache<String, Bucket> cache, String key, RateLimitProperties.Limit limit,
                                Counter rejections) {
        boolean allowed = cache.get(key, k -> newBucket(limit)).tryConsume(1);
        if (!allowed) {
            rejections.increment();
        }
        return allowed;
    }

    private Counter rejectionCounter(MeterRegistry meterRegistry, String limiter) {
        return Counter.builder("videoservice.ratelimit.rejected")
                .tag("limiter", limiter)
                .description("Requests rejected by rate limiting, per limiter")
                .register(meterRegistry);
    }

    private Bucket newBucket(RateLimitProperties.Limit limit) {
        Bandwidth bandwidth = Bandwidth.builder()
                .capacity(limit.capacity())
                .refillIntervally(limit.capacity(), limit.refillPeriod())
                .build();
        return Bucket.builder().addLimit(bandwidth).build();
    }

    private Cache<String, Bucket> buildCache(RateLimitProperties.Limit limit) {
        return Caffeine.newBuilder()
                .expireAfterAccess(limit.refillPeriod().multipliedBy(2))
                .maximumSize(10_000)
                .build();
    }
}
