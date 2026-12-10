package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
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

        awaitPermits(slots, 3);
    }

    @Test
    void zipFluxReleasesSlotWhenSubscriptionNeverArrives() {
        var service = new ShareZipStreamService();
        var slots = slotsOf(service);
        ReflectionTestUtils.setField(service, "subscribeTimeout", Duration.ofMillis(100));

        service.zipFlux(List.of());

        awaitPermits(slots, 3);
    }

    @Test
    void zipFluxReleasesSlotAfterCancellation() throws Exception {
        var service = new ShareZipStreamService();
        var slots = slotsOf(service);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/file", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 0);
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/file");
            var subscription = service.zipFlux(List.of(
                new ShareZipStreamService.ResolvedItem("a.bin",
                    new DownloadTarget.RemoteUri(uri)))).subscribe();
            Thread.sleep(200);
            subscription.dispose();

            awaitPermits(slots, 3);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void zipReadsLocalFileFromDisk() throws Exception {
        var service = new ShareZipStreamService();
        var slots = slotsOf(service);
        var file = Files.createTempFile("share-zip-", ".txt");
        Files.writeString(file, "hello-local");
        try {
            var data = DataBufferUtils.join(service.zipFlux(List.of(
                new ShareZipStreamService.ResolvedItem("a.txt",
                    new DownloadTarget.LocalFile(file, "a.txt", MediaType.TEXT_PLAIN))))
            ).block();

            assertNotNull(data);
            var bytes = new byte[data.readableByteCount()];
            data.read(bytes);
            DataBufferUtils.release(data);
            try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                var entry = zip.getNextEntry();
                assertNotNull(entry);
                assertEquals("a.txt", entry.getName());
            }
            awaitPermits(slots, 3);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    void redactStripsQueryStringFromMessages() {
        var error = new IllegalStateException(
            "GET https://s3.example/bucket/a.bin?X-Amz-Signature=secret&X-Amz-Date=20260225 failed");

        var redacted = ShareZipStreamService.redact(error);

        assertFalse(redacted.contains("X-Amz-Signature"));
        assertFalse(redacted.contains("secret"));
        assertTrue(redacted.contains("?<redacted>"));
        assertTrue(redacted.contains("IllegalStateException"));
    }

    private static void awaitPermits(Semaphore slots, int expected) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (slots.availablePermits() != expected) {
            if (System.nanoTime() > deadline) {
                fail("槽位未在期限内归还: " + slots.availablePermits());
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待槽位归还被中断");
            }
        }
        assertEquals(expected, slots.availablePermits());
    }

    private static Semaphore slotsOf(ShareZipStreamService service) {
        return (Semaphore) ReflectionTestUtils.getField(service, "slots");
    }
}
