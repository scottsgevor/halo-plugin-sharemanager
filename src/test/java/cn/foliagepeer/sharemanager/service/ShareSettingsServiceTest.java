package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ShareSettingsServiceTest {

    @Test
    void validPrefixes() {
        assertEquals("share", ShareSettingsService.normalize("share").orElseThrow());
        assertEquals("s", ShareSettingsService.normalize(" s ").orElseThrow());
        assertEquals("public/share",
            ShareSettingsService.normalize("/public/share/").orElseThrow());
        assertEquals("a-b_c", ShareSettingsService.normalize("a-b_c").orElseThrow());
    }

    @Test
    void invalidPrefixes() {
        assertTrue(ShareSettingsService.normalize(null).isEmpty());
        assertTrue(ShareSettingsService.normalize("").isEmpty());
        assertTrue(ShareSettingsService.normalize("   ").isEmpty());
        assertTrue(ShareSettingsService.normalize("/").isEmpty());
        assertTrue(ShareSettingsService.normalize("../x").isEmpty());
        assertTrue(ShareSettingsService.normalize("a//b").isEmpty());
        assertTrue(ShareSettingsService.normalize("a b").isEmpty());
        assertTrue(ShareSettingsService.normalize("console").isEmpty());
        assertTrue(ShareSettingsService.normalize("API").isEmpty());
        assertTrue(ShareSettingsService.normalize("api/v2").isEmpty());
        assertTrue(ShareSettingsService.normalize("x/../../y").isEmpty());
        assertTrue(ShareSettingsService.normalize("share manager").isEmpty());
    }
}
