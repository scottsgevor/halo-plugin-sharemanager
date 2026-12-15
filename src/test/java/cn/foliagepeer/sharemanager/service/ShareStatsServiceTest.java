package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.ShareManagerConstants;
import cn.foliagepeer.sharemanager.model.FileStat;
import cn.foliagepeer.sharemanager.model.ShareStat;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Sort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.extension.ListOptions;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class ShareStatsServiceTest {

    private ReactiveExtensionClient client;

    private ShareStatsService service;

    @BeforeEach
    void setUp() {
        client = mock(ReactiveExtensionClient.class);
        service = new ShareStatsService(client);
    }

    @Test
    void recordAccessBatchesUntilFlush() {
        service.recordAccess("share01");
        service.recordAccess("share01");
        service.recordDownload("share01");
        service.recordFileDownload("share01", "item01");
        service.recordFileDownload("share01", "item01");

        verifyNoInteractions(client);

        when(client.fetch(ShareStat.class, "share01")).thenReturn(Mono.empty());
        when(client.fetch(FileStat.class, "share01-item01")).thenReturn(Mono.empty());
        when(client.create(any(ShareStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.create(any(FileStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.flush().block();

        var shareCaptor = ArgumentCaptor.forClass(ShareStat.class);
        verify(client).create(shareCaptor.capture());
        var shareStat = shareCaptor.getValue();
        assertEquals("share01", shareStat.getMetadata().getName());
        assertEquals(2, shareStat.getSpec().getAccessCount());
        assertEquals(1, shareStat.getSpec().getDownloadCount());
        assertNotNull(shareStat.getSpec().getLastAccessAt());

        var fileCaptor = ArgumentCaptor.forClass(FileStat.class);
        verify(client).create(fileCaptor.capture());
        var fileStat = fileCaptor.getValue();
        assertEquals("share01-item01", fileStat.getMetadata().getName());
        assertEquals("share01",
            fileStat.getMetadata().getLabels().get(ShareManagerConstants.LABEL_SHARE));
        assertEquals(2, fileStat.getSpec().getDownloadCount());
        assertNotNull(fileStat.getSpec().getLastDownloadAt());
    }

    @Test
    void flushMergesIntoExistingStats() {
        var oldAccess = Instant.parse("2026-12-01T00:00:00Z");
        var oldDownload = Instant.parse("2026-12-01T00:00:00Z");
        when(client.fetch(ShareStat.class, "share01"))
            .thenReturn(Mono.just(shareStat("share01", 10, 4, oldAccess)));
        when(client.fetch(FileStat.class, "share01-item01"))
            .thenReturn(Mono.just(fileStat("share01-item01", 3, oldDownload)));
        when(client.update(any(ShareStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.update(any(FileStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.recordAccess("share01");
        service.recordAccess("share01");
        service.recordDownload("share01");
        service.recordFileDownload("share01", "item01");
        service.flush().block();

        var shareCaptor = ArgumentCaptor.forClass(ShareStat.class);
        verify(client).update(shareCaptor.capture());
        var updatedShare = shareCaptor.getValue();
        assertEquals(12, updatedShare.getSpec().getAccessCount());
        assertEquals(5, updatedShare.getSpec().getDownloadCount());
        assertTrue(updatedShare.getSpec().getLastAccessAt().isAfter(oldAccess));

        var fileCaptor = ArgumentCaptor.forClass(FileStat.class);
        verify(client).update(fileCaptor.capture());
        var updatedFile = fileCaptor.getValue();
        assertEquals(4, updatedFile.getSpec().getDownloadCount());
        assertTrue(updatedFile.getSpec().getLastDownloadAt().isAfter(oldDownload));
    }

    @Test
    void flushRequeuesFailedShareDelta() {
        when(client.fetch(ShareStat.class, "share01"))
            .thenAnswer(invocation -> Mono.just(shareStat("share01", 0, 0, null)));
        when(client.update(any(ShareStat.class)))
            .thenReturn(Mono.error(new IllegalStateException("write failed")));

        service.recordAccess("share01");
        service.flush().block();

        verify(client, times(1)).update(any(ShareStat.class));

        when(client.update(any(ShareStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        service.flush().block();

        var captor = ArgumentCaptor.forClass(ShareStat.class);
        verify(client, times(2)).update(captor.capture());
        assertEquals(1, captor.getAllValues().get(0).getSpec().getAccessCount());
        assertEquals(1, captor.getAllValues().get(1).getSpec().getAccessCount());
    }

    @Test
    void flushRequeuesFailedFileDelta() {
        when(client.fetch(FileStat.class, "share01-item01"))
            .thenAnswer(invocation -> Mono.just(fileStat("share01-item01", 0, null)));
        when(client.update(any(FileStat.class)))
            .thenReturn(Mono.error(new IllegalStateException("write failed")));

        service.recordFileDownload("share01", "item01");
        service.flush().block();

        verify(client, times(1)).update(any(FileStat.class));

        when(client.update(any(FileStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        service.flush().block();

        var captor = ArgumentCaptor.forClass(FileStat.class);
        verify(client, times(2)).update(captor.capture());
        assertEquals(1, captor.getAllValues().get(0).getSpec().getDownloadCount());
        assertEquals(1, captor.getAllValues().get(1).getSpec().getDownloadCount());
    }

    @Test
    void deleteStatsDiscardsPending() {
        when(client.listAll(eq(FileStat.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty());
        when(client.fetch(ShareStat.class, "s1")).thenReturn(Mono.empty());

        service.recordAccess("s1");
        service.recordFileDownload("s1", "i1");
        service.recordAccess("s2");

        service.deleteStats("s1").block();

        when(client.fetch(ShareStat.class, "s2")).thenReturn(Mono.empty());
        when(client.create(any(ShareStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        service.flush().block();

        var captor = ArgumentCaptor.forClass(ShareStat.class);
        verify(client).create(captor.capture());
        assertEquals("s2", captor.getValue().getMetadata().getName());
        verify(client, never()).create(any(FileStat.class));
    }

    @Test
    void deleteFileStatDiscardsPending() {
        when(client.fetch(FileStat.class, "s1-i1")).thenReturn(Mono.empty());
        service.recordFileDownload("s1", "i1");

        service.deleteFileStat("s1", "i1").block();
        service.flush().block();

        verify(client, never()).create(any(FileStat.class));
    }

    @Test
    void deleteStatsClearsPendingRecordedDuringDelete() {
        when(client.listAll(eq(FileStat.class), any(ListOptions.class), any(Sort.class)))
            .thenAnswer(invocation -> {
                service.recordAccess("s1");
                service.recordFileDownload("s1", "i1");
                return Flux.empty();
            });
        when(client.fetch(ShareStat.class, "s1")).thenReturn(Mono.empty());
        when(client.create(any(ShareStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(client.create(any(FileStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.recordAccess("s1");
        service.deleteStats("s1").block();
        service.flush().block();

        verify(client, never()).create(any(ShareStat.class));
        verify(client, never()).create(any(FileStat.class));
    }

    @Test
    void deleteFileStatClearsPendingRecordedDuringDelete() {
        when(client.fetch(FileStat.class, "s1-i1")).thenAnswer(invocation -> {
            service.recordFileDownload("s1", "i1");
            return Mono.empty();
        });
        when(client.create(any(FileStat.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.deleteFileStat("s1", "i1").block();
        service.flush().block();

        verify(client, never()).create(any(FileStat.class));
    }

    private static ShareStat shareStat(String name, long access, long download,
                                       Instant lastAccessAt) {
        var stat = new ShareStat();
        var metadata = new Metadata();
        metadata.setName(name);
        stat.setMetadata(metadata);
        stat.getSpec().setAccessCount(access);
        stat.getSpec().setDownloadCount(download);
        stat.getSpec().setLastAccessAt(lastAccessAt);
        return stat;
    }

    private static FileStat fileStat(String name, long download, Instant lastDownloadAt) {
        var stat = new FileStat();
        var metadata = new Metadata();
        metadata.setName(name);
        stat.setMetadata(metadata);
        stat.getSpec().setDownloadCount(download);
        stat.getSpec().setLastDownloadAt(lastDownloadAt);
        return stat;
    }
}
