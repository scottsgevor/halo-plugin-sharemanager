package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.Semaphore;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ShareZipStreamServiceTest {

    @Test
    void zipFluxRejectsWhenSlotsExhausted() {
        var service = new ShareZipStreamService();
        slotsOf(service).drainPermits();

        assertThrows(ShareZipStreamService.SlotUnavailableException.class,
            () -> service.zipFlux(List.of()));
    }

    @Test
    void zipFluxReleasesSlotAfterCompletion() {
        var service = new ShareZipStreamService();
        var slots = slotsOf(service);

        service.zipFlux(List.of()).then().block();

        assertEquals(3, slots.availablePermits());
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

    private static Semaphore slotsOf(ShareZipStreamService service) {
        return (Semaphore) ReflectionTestUtils.getField(service, "slots");
    }
}
