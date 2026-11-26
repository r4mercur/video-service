package com.bjarne.videoservice.urlimport.service;

import com.bjarne.videoservice.catalog.entity.Visibility;
import com.bjarne.videoservice.urlimport.dto.ImportVideoRequest;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UrlImportServiceTest {

    /**
     * With the flag off (the default), nothing else may run - not even the URL check. The
     * collaborators are null on purpose: touching any of them would fail this test.
     */
    @Test
    void disabledFeatureRefusesPreviewAndStartBeforeDoingAnything() {
        UrlImportService service = new UrlImportService(ImportUrlGuardTest.properties(), null, null, null, null,
                null, null, null, null, null, null, null, null);

        assertThatThrownBy(() -> service.preview("https://video.example/watch"))
                .isInstanceOf(ImportDisabledException.class);
        assertThatThrownBy(() -> service.start(UUID.randomUUID(), new ImportVideoRequest(
                "https://video.example/watch", "Title", null, 1L, Visibility.PUBLIC, true)))
                .isInstanceOf(ImportDisabledException.class);
    }
}
