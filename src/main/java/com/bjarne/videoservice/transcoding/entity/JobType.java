package com.bjarne.videoservice.transcoding.entity;

public enum JobType {
    TRANSCODE,
    VISIBILITY_MIGRATION,
    /**
     * Rewrites Content-Type and Cache-Control on a video's existing storage objects. Needed once,
     * for videos uploaded before CachePolicy existed - their objects carry no Cache-Control at
     * all. Queued rather than run inline because it is one storage round-trip per object, which
     * for a full-length video is thousands of them (CLAUDE.md 9.5 makes the same argument for
     * VISIBILITY_MIGRATION).
     *
     * <p>The column is a plain VARCHAR(30) with no CHECK constraint (V9), so adding this value
     * needs no migration.
     */
    CACHE_METADATA_BACKFILL,
    /**
     * Removes a video's storage objects and then its row (CLAUDE.md 9.7). Queued rather than run
     * in the DELETE request because emptying a full-length video's prefixes against a slow object
     * store outlasts HTTP timeouts. Claimed ahead of every other job type (findClaimable).
     */
    VIDEO_DELETION,
    /**
     * Downloads an admin-supplied URL with yt-dlp into source/{videoId}/ (CLAUDE.md 9.9) and then
     * queues a regular TRANSCODE job. A job of its own rather than a first stage of TRANSCODE, so
     * a failed download is retried without re-running a transcode, and a finished import leaves
     * the source exactly where an upload would - retention and re-transcode work unchanged.
     */
    URL_IMPORT
}
