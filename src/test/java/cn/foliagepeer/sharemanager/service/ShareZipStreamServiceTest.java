package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ShareZipStreamServiceTest {

    @Test
    void concurrentZipSlotsAreBounded() {
        var service = new ShareZipStreamService();
        assertTrue(service.tryAcquireSlot());
        assertTrue(service.tryAcquireSlot());
        assertTrue(service.tryAcquireSlot());
        assertFalse(service.tryAcquireSlot());
        service.releaseSlot();
        assertTrue(service.tryAcquireSlot());
    }

    @Test
    void redactStripsQueryStringFromMessages() {
        var error = new IllegalStateException(
            "GET https://s3.example/bucket/a.bin?X-Amz-Signature=secret&X-Amz-Date=2026 failed");

        var redacted = ShareZipStreamService.redact(error);

        assertFalse(redacted.contains("X-Amz-Signature"));
        assertFalse(redacted.contains("secret"));
        assertTrue(redacted.contains("?<redacted>"));
        assertTrue(redacted.contains("IllegalStateException"));
    }
}
