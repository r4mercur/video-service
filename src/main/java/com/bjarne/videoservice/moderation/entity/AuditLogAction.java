package com.bjarne.videoservice.moderation.entity;

public enum AuditLogAction {
    VIDEO_BLOCKED,
    VIDEO_UNBLOCKED,
    REPORT_DISMISSED,
    REPORT_UPHELD,
    AVATAR_REMOVED,
    /** An admin started a URL import (CLAUDE.md 9.9); the reason holds the source URL. */
    VIDEO_IMPORTED
}
