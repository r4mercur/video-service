package com.bjarne.videoservice.catalog.entity;

public enum VideoStatus {
    UPLOADING,
    /**
     * Created by an admin URL import (CLAUDE.md 9.9): a URL_IMPORT job is downloading the source.
     * Moves to PROCESSING once the source object exists and the TRANSCODE job is queued, or to
     * FAILED if the download cannot succeed.
     */
    IMPORTING,
    PROCESSING,
    READY,
    FAILED,
    BLOCKED,
    /**
     * DELETE was accepted and a VIDEO_DELETION job is emptying storage (CLAUDE.md 9.7). The video
     * is gone for everyone, its owner included, and never returns to another status - some of its
     * objects may already be deleted.
     */
    DELETING
}
