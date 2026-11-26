package com.bjarne.videoservice.catalog.service;

import com.bjarne.videoservice.catalog.repository.VideoRepository;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.UUID;

/** URL slug for a new video - shared by uploads and URL imports (CLAUDE.md 9.9). */
@Component
public class VideoSlugGenerator {

    private final VideoRepository videoRepository;

    public VideoSlugGenerator(VideoRepository videoRepository) {
        this.videoRepository = videoRepository;
    }

    public String uniqueSlug(String title) {
        String base = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (base.isEmpty()) {
            base = "video";
        }
        if (base.length() > 200) {
            base = base.substring(0, 200);
        }
        String slug = base;
        while (videoRepository.existsBySlug(slug)) {
            slug = base + "-" + UUID.randomUUID().toString().substring(0, 8);
        }
        return slug;
    }
}
