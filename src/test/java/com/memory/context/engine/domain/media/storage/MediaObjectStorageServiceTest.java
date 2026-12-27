package com.memory.context.engine.domain.media.storage;

import com.memory.context.engine.domain.media.service.MediaService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MediaObjectStorageServiceTest {

    @Test
    void autoModeFallsBackToPostgresWhenUnconfigured() {
        MediaStorageProperties props = new MediaStorageProperties();
        props.setProvider("auto");
        MediaObjectStorageService svc = new MediaObjectStorageService(props);
        svc.init();
        assertThat(svc.isR2Active()).isFalse();
        assertThat(svc.checkHealth().r2Configured()).isFalse();
    }

    @Test
    void r2ModeFailsFastWhenConfigMissing() {
        MediaStorageProperties props = new MediaStorageProperties();
        props.setProvider("r2");
        MediaObjectStorageService svc = new MediaObjectStorageService(props);
        assertThatThrownBy(svc::init)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MEDIA_STORAGE_PROVIDER=r2");
    }

    @Test
    void resolvesR2EndpointAndSanitizesObjectKeys() {
        MediaStorageProperties props = new MediaStorageProperties();
        props.setAccountId("abc123def456");
        assertThat(props.resolvedEndpoint()).isEqualTo("https://abc123def456.r2.cloudflarestorage.com");

        props.setEndpoint("https://abc123def456.eu.r2.cloudflarestorage.com/");
        assertThat(props.resolvedEndpoint()).isEqualTo("https://abc123def456.eu.r2.cloudflarestorage.com");

        props.setKeyPrefix("/prod/media/");
        MediaObjectStorageService svc = new MediaObjectStorageService(props);
        String key = svc.buildObjectKey("user/../evil", 42L, "../../my photo\"bad.png");
        assertThat(key).startsWith("prod/media/");
        assertThat(key).endsWith(".enc");
        assertThat(key).doesNotContain("evil");
        assertThat(key).doesNotContain("42");
        assertThat(key).doesNotContain("photo");
        assertThat(key).doesNotContain("\"");
        assertThat(key).doesNotContain("\\");
        assertThat(key.split("/")).hasSize(3); // prod/media/<uuid>.enc
        assertThat(MediaObjectStorageService.isEncryptedObjectKey(key)).isTrue();
    }

    @Test
    void contentDispositionProtectsAgainstXssAndHeaderInjection() {
        assertThat(MediaService.contentDispositionFor("text/html", "poc.html"))
                .isEqualTo("attachment; filename=\"poc.html\"");
        assertThat(MediaService.contentDispositionFor("image/svg+xml", "icon.svg"))
                .isEqualTo("attachment; filename=\"icon.svg\"");
        assertThat(MediaService.contentDispositionFor("application/javascript", "a.js"))
                .isEqualTo("attachment; filename=\"a.js\"");
        assertThat(MediaService.contentDispositionFor("image/png", "photo\r\n\"x.png"))
                .isEqualTo("inline; filename=\"photo___x.png\"");
    }
}
