package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class UploadBatchGuardTest {

    @Test
    void countsConcurrentBatchesAndClearsWhenLastEnds() {
        var guard = new UploadBatchGuard();

        guard.begin("share1");
        guard.begin("share1");
        assertTrue(guard.isActive("share1"));

        guard.end("share1");
        assertTrue(guard.isActive("share1"));

        guard.end("share1");
        assertFalse(guard.isActive("share1"));
    }

    @Test
    void ignoresBlankNames() {
        var guard = new UploadBatchGuard();

        guard.begin(" ");
        guard.end(null);

        assertFalse(guard.isActive(""));
        assertFalse(guard.isActive(null));
    }

    @Test
    void tracksSharesIndependently() {
        var guard = new UploadBatchGuard();

        guard.begin("share1");
        guard.begin("share2");
        guard.end("share1");

        assertFalse(guard.isActive("share1"));
        assertTrue(guard.isActive("share2"));
    }
}
