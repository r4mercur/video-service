package com.bjarne.videoservice.urlimport.service;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Turns yt-dlp's stderr into an {@link ImportFailedException}. yt-dlp has no machine-readable error
 * codes, so this matches on its messages - the order of the rules matters:
 * <ul>
 *   <li>proxy refusals and network errors come before everything else, because yt-dlp appends
 *       "please report this issue" to some of them too (observed with an unreachable proxy) - that
 *       phrase alone does not mean the extractor is broken;</li>
 *   <li>"confirm your age" comes before the bot check, both start with "Sign in to confirm".</li>
 * </ul>
 * Anything unrecognised is UNKNOWN and therefore retried; the raw output goes to the log via
 * {@link ImportFailedException#diagnostic()}, never to the admin.
 */
@Component
public class YtDlpErrorClassifier {

    private record Rule(ImportFailureReason reason, Pattern pattern) {
    }

    private static final List<Rule> RULES = List.of(
            // A CONNECT the egress proxy refused: a redirect or embed led to an internal address
            // or a non-standard port.
            rule(ImportFailureReason.FORBIDDEN_TARGET, "tunnel connection failed: 403", "x-squid-error"),
            rule(ImportFailureReason.NETWORK, "unable to connect to proxy", "proxyerror", "tunnel connection failed"),
            rule(ImportFailureReason.LOGIN_REQUIRED, "confirm your age", "age-restricted", "age restricted",
                    "inappropriate for some users"),
            rule(ImportFailureReason.BLOCKED, "not a bot", "not a robot"),
            rule(ImportFailureReason.DRM, "\\bdrm\\b"),
            rule(ImportFailureReason.GEO_BLOCKED, "not available in your country", "geo restrict", "geo-restrict",
                    "not available from your location"),
            rule(ImportFailureReason.LIVE, "live event will begin", "premieres in", "\\bis live\\b",
                    "live stream recording is not available"),
            rule(ImportFailureReason.UNAVAILABLE, "private video", "video unavailable", "video is unavailable",
                    "has been removed", "no longer available", "http error 404", "http error 410", "does not exist"),
            rule(ImportFailureReason.UNSUPPORTED, "unsupported url", "requested format is not available",
                    "no video formats found", "no media found", "is not a valid url"),
            rule(ImportFailureReason.LOGIN_REQUIRED, "login required", "\\bsign in\\b", "\\blog in\\b", "--cookies",
                    "members-only", "members only", "join this channel", "http error 401", "requires authentication"),
            rule(ImportFailureReason.BLOCKED, "http error 403"),
            rule(ImportFailureReason.NETWORK, "http error 429", "too many requests", "timed out", "timeout",
                    "connection reset", "connection refused", "connection aborted", "failed to resolve",
                    "name resolution", "name or service not known", "network is unreachable",
                    "remote end closed", "incompleteread", "http error 5\\d\\d"),
            rule(ImportFailureReason.EXTRACTOR_BROKEN, "unable to extract", "nsig extraction failed",
                    "signature extraction failed", "javascript runtime", "js runtime", "please report this issue",
                    "unable to decode"));

    public ImportFailedException classify(String stderr) {
        String errorLines = errorLines(stderr);
        String haystack = errorLines.toLowerCase(Locale.ROOT);
        for (Rule rule : RULES) {
            if (rule.pattern().matcher(haystack).find()) {
                return new ImportFailedException(rule.reason(), rule.reason().defaultMessage(), errorLines, null);
            }
        }
        return new ImportFailedException(ImportFailureReason.UNKNOWN, ImportFailureReason.UNKNOWN.defaultMessage(),
                errorLines, null);
    }

    /**
     * The "ERROR:" lines are what yt-dlp considers the failure; warnings before them ("WARNING:
     * [youtube] ...") often mention words like "sign in" without being the cause. Falls back to
     * the whole output when there is no ERROR line (e.g. the process crashed).
     */
    static String errorLines(String stderr) {
        if (stderr == null || stderr.isBlank()) {
            return "";
        }
        StringBuilder errors = new StringBuilder();
        for (String line : stderr.split("\\R")) {
            if (line.startsWith("ERROR:")) {
                errors.append(line).append('\n');
            }
        }
        String result = errors.isEmpty() ? stderr : errors.toString();
        // Bounded: this ends up in the log, and yt-dlp can print the whole format list.
        return result.length() > 4000 ? result.substring(result.length() - 4000) : result.strip();
    }

    private static Rule rule(ImportFailureReason reason, String... patterns) {
        return new Rule(reason, Pattern.compile(String.join("|", patterns)));
    }
}
