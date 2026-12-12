package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import cn.foliagepeer.sharemanager.ShareManagerConstants;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import run.halo.app.core.extension.attachment.Attachment;
import run.halo.app.core.extension.attachment.Constant;
import run.halo.app.extension.ListOptions;
import run.halo.app.core.extension.attachment.Group;
import run.halo.app.core.extension.service.AttachmentService;
import run.halo.app.extension.Metadata;
import run.halo.app.extension.ReactiveExtensionClient;

class AttachmentUploadServiceTest {

    private AttachmentService attachmentService;

    private ReactiveExtensionClient client;

    private ShareSettingsService settingsService;

    private ProtectedAttachmentRegistry protectedAttachmentRegistry;

    private UploadBatchGuard uploadBatchGuard;

    private AttachmentUploadService service;

    @BeforeEach
    void setUp() {
        attachmentService = mock(AttachmentService.class);
        client = mock(ReactiveExtensionClient.class);
        settingsService = mock(ShareSettingsService.class);
        protectedAttachmentRegistry = mock(ProtectedAttachmentRegistry.class);
        uploadBatchGuard = mock(UploadBatchGuard.class);
        service = new AttachmentUploadService(attachmentService, client, settingsService,
            protectedAttachmentRegistry, uploadBatchGuard);
        ReflectionTestUtils.setField(service, "finalizerWaitTimeout", Duration.ofMillis(200));
        ReflectionTestUtils.setField(service, "finalizerPollInterval", Duration.ofMillis(5));
    }

    @Test
    void uploadCreatesHiddenGroupAndUsesPolicy() {
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.empty());
        when(client.create(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        when(settingsService.attachmentPolicyName()).thenReturn(Mono.just("default-policy"));
        var attachment = attachment("att-1", "default-policy");
        when(attachmentService.upload(eq("default-policy"), eq("share-share001"),
            argThat(name -> name.matches("[a-z2-9]{16}-a\\.txt")), anyFlux(),
            eq(MediaType.TEXT_PLAIN)))
            .thenReturn(Mono.just(attachment));
        when(client.fetch(Attachment.class, "att-1")).thenReturn(Mono.just(attachment));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        var result = service.upload("share001", "标题", "dir/a.txt",
            Flux.empty(), MediaType.TEXT_PLAIN).block();

        assertNotNull(result);
        assertEquals("att-1", result.getMetadata().getName());
        assertEquals("a.txt", AttachmentUploadService.fileNameOf("dir/a.txt"));
        assertEquals("file", AttachmentUploadService.fileNameOf("dir/"));
        var captor = ArgumentCaptor.forClass(Group.class);
        verify(client).create(captor.capture());
        var created = captor.getValue();
        assertEquals("share-share001", created.getMetadata().getName());
        assertEquals("true", created.getMetadata().getLabels().get(Group.HIDDEN_LABEL));
        assertEquals("分享：标题", created.getSpec().getDisplayName());
        assertEquals("a.txt", attachment.getSpec().getDisplayName());
        assertEquals("share001", attachment.getMetadata().getLabels()
            .get(ShareManagerConstants.LABEL_SHARE_ATTACHMENT));
        verify(protectedAttachmentRegistry).protect(eq(attachment),
            eq(ShareLink.SourceType.UPLOADED), eq("share001"));
    }

    @Test
    void uploadCleansAttachmentWhenCancelledBeforeTagging() {
        when(client.fetch(Group.class, "share-share001"))
            .thenReturn(Mono.just(group("share-share001")));
        when(settingsService.attachmentPolicyName()).thenReturn(Mono.just("p"));
        var attachment = attachment("att-cancel", "p");
        when(attachmentService.upload(eq("p"), eq("share-share001"), anyString(),
            anyFlux(), any())).thenReturn(Mono.just(attachment));
        // 首次 fetch（tagAttachment）挂起模拟取消；随后 deleteAttachment 的 fetch 返回附件
        when(client.fetch(Attachment.class, "att-cancel"))
            .thenReturn(Mono.never(), Mono.just(attachment));
        when(client.delete(any(Attachment.class))).thenReturn(Mono.just(attachment));

        var disposable = service.upload("share001", "标题", "a.png",
            Flux.empty(), MediaType.IMAGE_PNG).subscribe();
        disposable.dispose();

        verify(client, timeout(1000)).delete(any(Attachment.class));
    }

    @Test
    void storageFileNameIsUnguessable() {
        var first = AttachmentUploadService.storageFileNameOf("dir/期末试卷.pdf");
        var second = AttachmentUploadService.storageFileNameOf("dir/期末试卷.pdf");

        assertTrue(first.matches("[a-z2-9]{16}-期末试卷\\.pdf"), first);
        assertFalse(first.equals(second));
        assertTrue(AttachmentUploadService.storageFileNameOf("dir/")
            .matches("[a-z2-9]{16}-file"));
    }

    @Test
    void storageFileNameFitsUtf8ByteLimit() {
        var longName = "长".repeat(84) + ".docx";
        var stored = AttachmentUploadService.storageFileNameOf(longName);

        assertTrue(stored.getBytes(StandardCharsets.UTF_8).length <= 240, stored);
        assertTrue(stored.matches("[a-z2-9]{16}\\.docx"), stored);
        assertTrue(AttachmentUploadService.storageFileNameOf(
            "长".repeat(84) + "." + "x".repeat(40)).matches("[a-z2-9]{16}"));
    }

    @Test
    void displayNameRestoredToOriginalName() {
        when(client.fetch(Group.class, "share-share001"))
            .thenReturn(Mono.just(group("share-share001")));
        when(settingsService.attachmentPolicyName()).thenReturn(Mono.just("p"));
        var attachment = attachment("att-3", "p");
        when(attachmentService.upload(eq("p"), eq("share-share001"),
            argThat(name -> name.matches("[a-z2-9]{16}-a\\.txt")), anyFlux(), any()))
            .thenAnswer(invocation -> {
                attachment.getSpec().setDisplayName(invocation.getArgument(2));
                return Mono.just(attachment);
            });
        when(client.fetch(Attachment.class, "att-3")).thenReturn(Mono.just(attachment));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.upload("share001", "t", "dir/a.txt", Flux.empty(),
            MediaType.TEXT_PLAIN).block();

        assertEquals("a.txt", attachment.getSpec().getDisplayName());
    }

    @Test
    void uploadReusesExistingGroup() {
        when(client.fetch(Group.class, "share-share001"))
            .thenReturn(Mono.just(group("share-share001")));
        when(settingsService.attachmentPolicyName()).thenReturn(Mono.just("p"));
        var attachment = attachment("att-2", "p");
        when(attachmentService.upload(eq("p"), eq("share-share001"),
            argThat(name -> name.matches("[a-z2-9]{16}-a")), anyFlux(), any()))
            .thenReturn(Mono.just(attachment));
        when(client.fetch(Attachment.class, "att-2")).thenReturn(Mono.just(attachment));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.upload("share001", "t", "a", Flux.empty(), MediaType.TEXT_PLAIN).block();

        verify(client, never()).create(any());
    }

    @Test
    void deleteShareAttachmentsAndGroupDeletesOnlyMatchingGroup() {
        var a1 = groupAttachment("att-a");
        var a2 = groupAttachment("att-b");
        var a3 = groupAttachment("att-c");
        var other = attachment("att-x", "default-policy");
        other.getSpec().setGroupName("other-group");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1, a2, a3, other));
        stubFetch(a1, a2, a3, other);
        when(client.delete(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var group = group("share-share001");
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.just(group));
        when(client.delete(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.deleteShareAttachmentsAndGroup("share001").block();

        verify(client, times(3)).delete(any(Attachment.class));
        verify(client).delete(group);
        verify(client, never()).delete(other);
        verify(protectedAttachmentRegistry).unprotect("att-a", "share001");
        verify(protectedAttachmentRegistry).unprotect("att-b", "share001");
        verify(protectedAttachmentRegistry).unprotect("att-c", "share001");
    }

    @Test
    void deleteShareAttachmentsAndGroupKeepsProtectionWhenDeleteFails() {
        var failing = groupAttachment("att-a");
        var ok = groupAttachment("att-b");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(failing, ok));
        stubFetch(failing, ok);
        when(client.delete(failing)).thenReturn(Mono.error(new RuntimeException("boom")));
        when(client.delete(ok))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var group = group("share-share001");
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.just(group));
        when(client.delete(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.deleteShareAttachmentsAndGroup("share001").block();

        verify(protectedAttachmentRegistry, never()).unprotect("att-a", "share001");
        verify(protectedAttachmentRegistry).unprotect("att-b", "share001");
    }

    @Test
    void deleteShareAttachmentsAndGroupFallsBackToGroupScanWithoutLabels() {
        var a1 = groupAttachment("att-a");
        var a2 = groupAttachment("att-b");
        var other = attachment("att-x", "default-policy");
        other.getSpec().setGroupName("other-group");
        // 第一次 label 查询为空（存量附件无 label），第二次按 Group 全表兜底
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty(), Flux.just(a1, a2, other));
        stubFetch(a1, a2);
        when(client.delete(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var group = group("share-share001");
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.just(group));
        when(client.delete(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.deleteShareAttachmentsAndGroup("share001").block();

        verify(client, times(2)).listAll(eq(Attachment.class), any(ListOptions.class),
            any(Sort.class));
        verify(client).delete(a1);
        verify(client).delete(a2);
        verify(client, never()).delete(other);
        verify(client).delete(group);
    }

    @Test
    void deleteShareAttachmentsAndGroupSkipsFullScanWhenGroupEmpty() {
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty(), Flux.empty());
        var group = group("share-share001");
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.just(group));
        when(client.delete(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.deleteShareAttachmentsAndGroup("share001").block();

        // label 查询 + spec.groupName 字段查询，各一次；空分享不再触发全表扫描
        verify(client, times(2)).listAll(eq(Attachment.class), any(ListOptions.class),
            any(Sort.class));
        verify(client).delete(group);
    }

    @Test
    void deleteShareAttachmentsAndGroupFallsBackToFullScanWhenFieldQueryFails() {
        var a1 = groupAttachment("att-a");
        var a2 = groupAttachment("att-b");
        var other = attachment("att-x", "default-policy");
        other.getSpec().setGroupName("other-group");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.empty(),
                Flux.<Attachment>error(new RuntimeException("field not indexed")),
                Flux.just(a1, a2, other));
        stubFetch(a1, a2);
        when(client.delete(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var group = group("share-share001");
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.just(group));
        when(client.delete(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.deleteShareAttachmentsAndGroup("share001").block();

        verify(client, times(3)).listAll(eq(Attachment.class), any(ListOptions.class),
            any(Sort.class));
        verify(client).delete(a1);
        verify(client).delete(a2);
        verify(client, never()).delete(other);
        verify(client).delete(group);
    }

    @Test
    void retainShareAttachmentsUngroupsAndMarksRetained() {
        var a1 = shareAttachment("att-a", "share001");
        var a2 = shareAttachment("att-b", "share001");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1, a2));
        when(client.fetch(Attachment.class, "att-a")).thenReturn(Mono.just(a1));
        when(client.fetch(Attachment.class, "att-b")).thenReturn(Mono.just(a2));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        var group = group("share-share001");
        when(client.fetch(Group.class, "share-share001")).thenReturn(Mono.just(group));
        when(client.delete(any(Group.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.retainShareAttachmentsAndDeleteGroup("share001").block();

        for (var attachment : List.of(a1, a2)) {
            assertNull(attachment.getSpec().getGroupName());
            var labels = attachment.getMetadata().getLabels();
            assertEquals("true",
                labels.get(ShareManagerConstants.LABEL_SHARE_RETAINED));
            assertFalse(labels.containsKey(
                ShareManagerConstants.LABEL_SHARE_ATTACHMENT));
        }
        verify(client, never()).delete(any(Attachment.class));
        verify(client).delete(group);
        verify(protectedAttachmentRegistry).unprotect("att-a", "share001");
        verify(protectedAttachmentRegistry).unprotect("att-b", "share001");
    }

    @Test
    void retainAttachmentReturnsTrueAndDoesNotUnprotectItself() {
        var attachment = shareAttachment("att-c", "share001");
        when(client.fetch(Attachment.class, "att-c")).thenReturn(Mono.just(attachment));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        var retained = service.retainAttachment("att-c").block();

        assertEquals(Boolean.TRUE, retained);
        verify(protectedAttachmentRegistry, never()).unprotect(anyString(), anyString());
    }

    @Test
    void retainAttachmentReturnsFalseOnError() {
        when(client.fetch(Attachment.class, "att-d"))
            .thenReturn(Mono.error(new RuntimeException("boom")));

        var retained = service.retainAttachment("att-d").block();

        assertEquals(Boolean.FALSE, retained);
        verify(protectedAttachmentRegistry, never()).unprotect(anyString(), anyString());
    }

    @Test
    void retainShareAttachmentsKeepsGroupWhenSingleReleaseFails() {
        var failing = shareAttachment("att-a", "share001");
        var ok = shareAttachment("att-b", "share001");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(failing, ok));
        when(client.fetch(Attachment.class, "att-a"))
            .thenReturn(Mono.error(new RuntimeException("boom")));
        when(client.fetch(Attachment.class, "att-b")).thenReturn(Mono.just(ok));
        when(client.update(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.retainShareAttachmentsAndDeleteGroup("share001").block();

        assertNull(ok.getSpec().getGroupName());
        assertEquals("true", ok.getMetadata().getLabels()
            .get(ShareManagerConstants.LABEL_SHARE_RETAINED));
        // 有附件保留失败时不得删除 Group，避免其成为孤儿
        verify(client, never()).delete(any(Group.class));
    }

    @Test
    void shouldDeleteReadsSettings() {
        when(settingsService.shouldDeleteShareAttachments()).thenReturn(false);
        assertFalse(service.shouldDelete());
        when(settingsService.shouldDeleteShareAttachments()).thenReturn(true);
        assertTrue(service.shouldDelete());
    }

    @Test
    void cleanupOrphanAttachmentsKeepsReferencedAttachment() {
        var a1 = aged(orphanCandidate("att-a", "shareExists"), Duration.ofHours(25));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareExists"))
            .thenReturn(Mono.just(shareLinkWithItems("shareExists", "att-a")));

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupOrphanAttachmentsDeletesUnreferencedWhenShareExists() {
        var a1 = aged(orphanCandidate("att-a", "shareExists"), Duration.ofMinutes(20));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareExists"))
            .thenReturn(Mono.just(shareLinkWithItems("shareExists", "other-att")));
        when(client.fetch(Attachment.class, "att-a")).thenReturn(Mono.just(a1));
        when(client.delete(any(Attachment.class))).thenReturn(Mono.just(a1));

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(1L, count);
        verify(client).delete(a1);
        verify(protectedAttachmentRegistry).unprotect("att-a", "shareExists");
    }

    @Test
    void cleanupOrphanAttachmentsSkipsWhileBatchActive() {
        var a1 = aged(orphanCandidate("att-a", "shareExists"), Duration.ofMinutes(20));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(uploadBatchGuard.isActive("shareExists")).thenReturn(true);

        var skipped = service.cleanupOrphanAttachments().block();

        assertEquals(0L, skipped);
        verify(client, never()).fetch(ShareLink.class, "shareExists");
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupOrphanAttachmentsKeepsUnreferencedWithinGrace() {
        var a1 = aged(orphanCandidate("att-a", "shareExists"), Duration.ofMinutes(5));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareExists"))
            .thenReturn(Mono.just(shareLinkWithItems("shareExists", "other-att")));

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupOrphanAttachmentsKeepsMissingShareWithinLongGrace() {
        var a1 = aged(orphanCandidate("att-a", "shareGone"), Duration.ofHours(2));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareGone")).thenReturn(Mono.empty());

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupOrphanAttachmentsDeletesWhenShareMissing() {
        var a1 = aged(orphanCandidate("att-a", "shareGone"), Duration.ofHours(25));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareGone")).thenReturn(Mono.empty());
        when(client.fetch(Attachment.class, "att-a")).thenReturn(Mono.just(a1));
        when(client.delete(any(Attachment.class))).thenReturn(Mono.just(a1));

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(1L, count);
        verify(client).delete(a1);
    }

    @Test
    void cleanupOrphanAttachmentsSkipsRetainedAttachments() {
        var a1 = aged(orphanCandidate("att-a", "shareGone"), Duration.ofHours(25));
        a1.getMetadata().getLabels()
            .put(ShareManagerConstants.LABEL_SHARE_RETAINED, "true");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        verify(client, never()).fetch(eq(ShareLink.class), anyString());
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupOrphanAttachmentsSkipsWhenShareLookupFails() {
        var a1 = aged(orphanCandidate("att-a", "shareErr"), Duration.ofHours(25));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareErr"))
            .thenReturn(Mono.error(new RuntimeException("db down")));

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void uploadFailsWhenPolicyMissing() {
        when(client.fetch(Group.class, "share-share001"))
            .thenReturn(Mono.just(group("share-share001")));
        when(settingsService.attachmentPolicyName())
            .thenReturn(Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "未配置存储策略")));

        var error = assertThrows(ResponseStatusException.class,
            () -> service.upload("share001", "t", "a", Flux.empty(),
                MediaType.TEXT_PLAIN).block());

        assertEquals(400, error.getStatusCode().value());
        verify(attachmentService, never()).upload(anyString(), any(), anyString(),
            anyFlux(), any());
    }

    @SuppressWarnings("unchecked")
    private static Flux<DataBuffer> anyFlux() {
        return any(Flux.class);
    }

    private void stubFetch(Attachment... attachments) {
        for (var attachment : attachments) {
            when(client.fetch(Attachment.class, attachment.getMetadata().getName()))
                .thenReturn(Mono.just(attachment));
        }
    }

    @Test
    void retainShareAttachmentsKeepsGroupWhenUpdatesKeepConflicting() {
        var a1 = shareAttachment("att-a", "share001");
        var a2 = shareAttachment("att-b", "share001");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1, a2));
        when(client.fetch(Attachment.class, "att-a")).thenReturn(Mono.just(a1));
        when(client.fetch(Attachment.class, "att-b")).thenReturn(Mono.just(a2));
        when(client.update(any(Attachment.class)))
            .thenThrow(new FakeOptimisticLockException("simulated conflict"));

        service.retainShareAttachmentsAndDeleteGroup("share001").block();

        verify(client, never()).delete(any(Group.class));
    }

    @Test
    void cleanupOrphanAttachmentsSkipsRecentAttachments() {
        var a1 = aged(orphanCandidate("att-a", "shareGone"), Duration.ofHours(1));
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareGone")).thenReturn(Mono.empty());

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        // 新逻辑先读取分享判断引用关系，再按宽限期决定是否删除
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupOrphanAttachmentsSkipsMissingCreationTimestamp() {
        var a1 = orphanCandidate("att-a", "shareGone");
        when(client.listAll(eq(Attachment.class), any(ListOptions.class), any(Sort.class)))
            .thenReturn(Flux.just(a1));
        when(client.fetch(ShareLink.class, "shareGone")).thenReturn(Mono.empty());

        var count = service.cleanupOrphanAttachments().block();

        assertEquals(0L, count);
        verify(client, never()).delete(any(Attachment.class));
    }

    @Test
    void deleteAttachmentSkipsWaitWhenFinalizerPresent() {
        var att = attachment("att-f", "default-policy");
        att.getMetadata().setCreationTimestamp(Instant.now());
        att.getMetadata().setFinalizers(Set.of(Constant.FINALIZER_NAME));
        when(client.fetch(Attachment.class, "att-f")).thenReturn(Mono.just(att));
        when(client.delete(att)).thenReturn(Mono.just(att));

        assertEquals(Boolean.TRUE, service.deleteAttachment("att-f").block());

        verify(client, times(2)).fetch(Attachment.class, "att-f");
        verify(attachmentService, never()).delete(any(Attachment.class));
    }

    @Test
    void deleteAttachmentWaitsForFinalizerBeforeDeleting() {
        var recent = attachment("att-w", "default-policy");
        recent.getMetadata().setCreationTimestamp(Instant.now());
        var withFinalizer = attachment("att-w", "default-policy");
        withFinalizer.getMetadata().setCreationTimestamp(
            recent.getMetadata().getCreationTimestamp());
        withFinalizer.getMetadata().setFinalizers(Set.of(Constant.FINALIZER_NAME));
        var fetches = new AtomicInteger();
        when(client.fetch(Attachment.class, "att-w")).thenAnswer(invocation ->
            Mono.just(fetches.incrementAndGet() >= 2 ? withFinalizer : recent));
        when(client.delete(withFinalizer)).thenReturn(Mono.just(withFinalizer));

        assertEquals(Boolean.TRUE,
            service.deleteAttachment("att-w").block(Duration.ofSeconds(2)));

        verify(attachmentService, never()).delete(any(Attachment.class));
    }

    @Test
    void deleteAttachmentFallsBackWhenFinalizerNeverArrives() {
        var att = attachment("att-t", "default-policy");
        att.getMetadata().setCreationTimestamp(Instant.now());
        when(client.fetch(Attachment.class, "att-t")).thenReturn(Mono.just(att));
        when(attachmentService.delete(att)).thenReturn(Mono.just(att));
        when(client.delete(att)).thenReturn(Mono.just(att));

        assertEquals(Boolean.TRUE,
            service.deleteAttachment("att-t").block(Duration.ofSeconds(2)));

        verify(attachmentService, times(1)).delete(att);
        verify(client).delete(att);
    }

    @Test
    void deleteAttachmentFallbackToleratesMissingResource() {
        var att = attachment("att-e", "default-policy");
        att.getMetadata().setCreationTimestamp(Instant.now());
        when(client.fetch(Attachment.class, "att-e")).thenReturn(Mono.just(att));
        when(attachmentService.delete(att))
            .thenReturn(Mono.error(new ExtensionNotFoundException("gone")));
        when(client.delete(att)).thenReturn(Mono.just(att));

        assertEquals(Boolean.TRUE,
            service.deleteAttachment("att-e").block(Duration.ofSeconds(2)));

        verify(client).delete(att);
    }

    @Test
    void deleteAttachmentDoesNotWaitForOldAttachment() {
        var att = aged(attachment("att-o", "default-policy"), Duration.ofMinutes(2));
        when(client.fetch(Attachment.class, "att-o")).thenReturn(Mono.just(att));
        when(client.delete(att)).thenReturn(Mono.just(att));

        assertEquals(Boolean.TRUE, service.deleteAttachment("att-o").block());

        verify(client, times(2)).fetch(Attachment.class, "att-o");
        verify(attachmentService, never()).delete(any(Attachment.class));
    }

    @Test
    void cleanupUnprotectsOnlySuccessfullyDeletedLabeledAttachments() {
        var ok = shareAttachment("att-ok", "share001");
        var failed = shareAttachment("att-fail", "share001");
        var noLabel = attachment("att-nolabel", "default-policy");
        when(client.fetch(Attachment.class, "att-ok")).thenReturn(Mono.just(ok));
        when(client.fetch(Attachment.class, "att-fail"))
            .thenReturn(Mono.error(new RuntimeException("boom")));
        when(client.fetch(Attachment.class, "att-nolabel")).thenReturn(Mono.just(noLabel));
        when(client.delete(any(Attachment.class)))
            .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        service.cleanup(List.of(ok, failed, noLabel)).block();

        verify(protectedAttachmentRegistry).unprotect("att-ok", "share001");
        verify(protectedAttachmentRegistry, never()).unprotect(eq("att-fail"), anyString());
        verify(protectedAttachmentRegistry, never()).unprotect(eq("att-nolabel"), anyString());
    }

    /** 模拟 Halo application 模块的异常类型（插件编译期不可见，按类型名容错）。 */
    static class ExtensionNotFoundException extends RuntimeException {

        ExtensionNotFoundException(String message) {
            super(message);
        }
    }

    static class FakeOptimisticLockException extends OptimisticLockingFailureException {

        FakeOptimisticLockException(String message) {
            super(message);
        }
    }

    private static Attachment aged(Attachment attachment, Duration age) {
        attachment.getMetadata().setCreationTimestamp(Instant.now().minus(age));
        return attachment;
    }

    private static Attachment shareAttachment(String name, String shareName) {
        var attachment = groupAttachment(name);
        attachment.getMetadata().setLabels(new HashMap<>(Map.of(
            ShareManagerConstants.LABEL_SHARE_ATTACHMENT, shareName)));
        return attachment;
    }

    private static Attachment orphanCandidate(String name, String shareName) {
        var attachment = attachment(name, "default-policy");
        attachment.getMetadata().setLabels(new HashMap<>(Map.of(
            ShareManagerConstants.LABEL_SHARE_ATTACHMENT, shareName)));
        return attachment;
    }

    private static ShareLink shareLinkWithItems(String name, String... attachmentNames) {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName(name);
        link.setMetadata(metadata);
        var items = new ArrayList<ShareLink.Item>();
        for (var attachmentName : attachmentNames) {
            var item = new ShareLink.Item();
            item.setAttachmentName(attachmentName);
            items.add(item);
        }
        link.getSpec().setItems(items);
        return link;
    }

    private static Group group(String name) {
        var group = new Group();
        var metadata = new Metadata();
        metadata.setName(name);
        group.setMetadata(metadata);
        return group;
    }

    private static Attachment groupAttachment(String name) {
        var attachment = attachment(name, "default-policy");
        attachment.getSpec().setGroupName("share-share001");
        return attachment;
    }

    private static Attachment attachment(String name, String policyName) {
        var attachment = new Attachment();
        var metadata = new Metadata();
        metadata.setName(name);
        attachment.setMetadata(metadata);
        attachment.setSpec(new Attachment.AttachmentSpec());
        attachment.getSpec().setPolicyName(policyName);
        attachment.getSpec().setDisplayName("a.txt");
        attachment.getSpec().setSize(3L);
        attachment.getSpec().setMediaType("text/plain");
        return attachment;
    }
}
