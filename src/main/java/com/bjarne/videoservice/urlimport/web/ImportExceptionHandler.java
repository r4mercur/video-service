package com.bjarne.videoservice.urlimport.web;

import com.bjarne.videoservice.urlimport.service.ImportDisabledException;
import com.bjarne.videoservice.urlimport.service.ImportFailedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Import errors as ProblemDetail (CLAUDE.md 3.2). Scoped to the import controller and ordered
 * ahead of GlobalExceptionHandler, whose catch-all would otherwise turn every failed preview into
 * an opaque 500.
 *
 * <ul>
 *   <li>permanent failure (playlist, too long, unavailable, ...) - 422, the link itself is the problem;</li>
 *   <li>transient failure (network, timeout) - 502, the site is the problem, retrying may help;</li>
 *   <li>feature flag off - 503.</li>
 * </ul>
 * The {@code reason} property lets the frontend react to specific cases without parsing text.
 */
@RestControllerAdvice(assignableTypes = AdminImportController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ImportExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ImportExceptionHandler.class);

    @ExceptionHandler(ImportFailedException.class)
    public ProblemDetail handleImportFailed(ImportFailedException ex) {
        if (ex.diagnostic() != null) {
            log.info("URL import rejected ({}): {}", ex.reason(), ex.diagnostic());
        }
        HttpStatus status = ex.isPermanent() ? HttpStatus.UNPROCESSABLE_CONTENT : HttpStatus.BAD_GATEWAY;
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, ex.getMessage());
        problem.setProperty("reason", ex.reason().name());
        return problem;
    }

    @ExceptionHandler(ImportDisabledException.class)
    public ProblemDetail handleDisabled(ImportDisabledException ex) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
    }
}
