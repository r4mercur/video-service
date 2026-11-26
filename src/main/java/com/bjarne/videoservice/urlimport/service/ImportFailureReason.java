package com.bjarne.videoservice.urlimport.service;

/**
 * Why a URL import (CLAUDE.md 9.9) failed. The names double as the {@code reason} tag of the
 * import metrics - a fixed set, so an arbitrary site can never mint a new Prometheus series
 * (same reasoning as §9.6). The default messages are shown to the admin as they are: they go into
 * transcode_jobs.last_error and ProblemDetail responses, so they must never carry raw yt-dlp output.
 */
public enum ImportFailureReason {

    INVALID_URL(true, "This is not a valid http(s) link."),
    FORBIDDEN_TARGET(true, "This link leads to a private or internal address and cannot be imported."),
    UNSUPPORTED(true, "No downloadable video was found at this link."),
    PLAYLIST(true, "This link is a playlist or channel - paste the link of a single video."),
    LIVE(true, "Live streams and upcoming premieres cannot be imported."),
    TOO_LONG(true, "The video is longer than the 2-hour limit."),
    TOO_LARGE(true, "The video is larger than the upload size limit."),
    UNAVAILABLE(true, "The video is unavailable, private or has been removed."),
    LOGIN_REQUIRED(true, "The site requires a login or age verification for this video."),
    GEO_BLOCKED(true, "The video is not available in the server's country."),
    DRM(true, "The video is DRM-protected and cannot be downloaded."),
    /** Bot check or HTTP 403 from the site - retrying from the same IP does not help. */
    BLOCKED(true, "The site refused the download from this server (bot check or HTTP 403)."),
    /** The installed yt-dlp no longer understands the site, or cannot run at all - needs an image update. */
    EXTRACTOR_BROKEN(true, "The installed yt-dlp version cannot read this site - an update is needed."),
    INVALID_MEDIA(true, "The downloaded file is not a supported video."),
    TIMEOUT(false, "The download took too long."),
    NETWORK(false, "The site could not be reached."),
    UNKNOWN(false, "The download failed.");

    private final boolean permanent;
    private final String defaultMessage;

    ImportFailureReason(boolean permanent, String defaultMessage) {
        this.permanent = permanent;
        this.defaultMessage = defaultMessage;
    }

    /** Permanent failures fail the video at once; the others go through the job's retry/backoff. */
    public boolean permanent() {
        return permanent;
    }

    public String defaultMessage() {
        return defaultMessage;
    }

    public String tag() {
        return name().toLowerCase();
    }
}
