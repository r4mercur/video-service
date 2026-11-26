-- URL import (CLAUDE.md 9.9): an admin hands the backend a link instead of a file, a URL_IMPORT job
-- downloads it with yt-dlp into source/{videoId}/, and only then the regular TRANSCODE job runs.
-- transcode_jobs.type is a plain VARCHAR(30) without a CHECK constraint (V9), so the new job type
-- needs no migration - only the video status and the audit action do.

-- IMPORTING: the row exists, the URL_IMPORT job has not produced a source object yet. Kept apart
-- from UPLOADING (bytes coming from the browser, an upload session exists) and PROCESSING
-- (transcoding) so the frontend and the videoservice_videos gauge can tell the phases apart.
ALTER TABLE videos DROP CONSTRAINT videos_status_check;

ALTER TABLE videos
    ADD CONSTRAINT videos_status_check
        CHECK (status IN ('UPLOADING', 'IMPORTING', 'PROCESSING', 'READY', 'FAILED', 'BLOCKED', 'DELETING'));

-- The page a video was imported from, NULL for regular uploads. A rights holder's takedown
-- request names the original - this is how the copy is found, and it stays after the 30-day
-- source retention (CLAUDE.md 9.2) has removed the downloaded file itself.
ALTER TABLE videos
    ADD COLUMN source_url TEXT;

-- Importing is an admin action that puts third-party content on the platform under the
-- operator's control (CLAUDE.md 12), so it is audit-logged like the moderation actions.
ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;

ALTER TABLE audit_log
    ADD CONSTRAINT audit_log_action_check CHECK (action IN
        ('VIDEO_BLOCKED', 'VIDEO_UNBLOCKED', 'REPORT_DISMISSED', 'REPORT_UPHELD', 'AVATAR_REMOVED',
         'VIDEO_IMPORTED'));
