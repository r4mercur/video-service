package com.bjarne.videoservice.urlimport.dto;

import java.util.UUID;

/** Progress is then polled via GET /api/videos/{videoId}/status, as for an upload. */
public record ImportVideoResponse(UUID videoId) {
}
