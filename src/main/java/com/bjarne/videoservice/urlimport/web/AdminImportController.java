package com.bjarne.videoservice.urlimport.web;

import com.bjarne.videoservice.urlimport.dto.ImportPreviewResponse;
import com.bjarne.videoservice.urlimport.dto.ImportSettingsResponse;
import com.bjarne.videoservice.urlimport.dto.ImportVideoRequest;
import com.bjarne.videoservice.urlimport.dto.ImportVideoResponse;
import com.bjarne.videoservice.urlimport.service.UrlImportService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * URL import (CLAUDE.md 9.9) - admins only, like everything under /api/admin. The imported video
 * belongs to the admin who started it, so its progress is polled through the regular owner
 * endpoint GET /api/videos/{id}/status.
 */
@RestController
@PreAuthorize("hasRole('ADMIN')")
public class AdminImportController {

    private final UrlImportService importService;

    public AdminImportController(UrlImportService importService) {
        this.importService = importService;
    }

    @GetMapping("/api/admin/imports/settings")
    public ImportSettingsResponse settings() {
        return importService.settings();
    }

    @GetMapping("/api/admin/imports/preview")
    public ImportPreviewResponse preview(@RequestParam String url) {
        return importService.preview(url);
    }

    /** 202: the video exists, the download is queued. */
    @PostMapping("/api/admin/imports")
    public ResponseEntity<ImportVideoResponse> start(@Valid @RequestBody ImportVideoRequest request,
                                                     JwtAuthenticationToken authentication) {
        UUID adminUserId = UUID.fromString(authentication.getToken().getSubject());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(importService.start(adminUserId, request));
    }
}
