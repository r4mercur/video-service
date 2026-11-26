package com.bjarne.videoservice.urlimport.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * URL import metrics (CLAUDE.md 9.9). Every tag value comes from a fixed set - the failure reason
 * enum, "youtube"/"other"/"unknown" - and never from the URL or host: admins can paste any site,
 * and each distinct tag value would become a permanent Prometheus series (§9.6).
 *
 * <p>The job duration is already covered by JobPoller's videoservice.job.duration{type="url_import"}.
 */
@Component
public class ImportMetrics {

    private final MeterRegistry registry;
    private final Counter started;

    public ImportMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.started = Counter.builder("videoservice.imports.started")
                .description("URL imports started by an admin")
                .register(registry);
    }

    public void recordStarted() {
        started.increment();
    }

    /** One download attempt in the worker; a retried import counts once per attempt. */
    public void recordAttempt(String outcome, ImportFailureReason reason, String sourceKind) {
        Counter.builder("videoservice.imports.attempts")
                .tag("outcome", outcome)
                .tag("reason", reason == null ? "none" : reason.tag())
                .tag("source", sourceKind == null ? "unknown" : sourceKind)
                .description("URL import download attempts by outcome and failure reason")
                .register(registry)
                .increment();
    }

    public void recordPreview(String outcome, ImportFailureReason reason) {
        Counter.builder("videoservice.imports.previews")
                .tag("outcome", outcome)
                .tag("reason", reason == null ? "none" : reason.tag())
                .description("URL import previews (metadata lookups in the request thread)")
                .register(registry)
                .increment();
    }
}
