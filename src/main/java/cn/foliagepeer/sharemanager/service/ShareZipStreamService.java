package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.util.FileNames;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * 分享整包 ZIP 流式打包：不落临时文件，每次仅缓冲一个 64KB chunk。
 *
 * <p>并发槽位在创建时同步获取（保留 429 语义），生命周期绑定到写线程：
 * 写线程等待响应订阅后才开始打包，结束/中止后统一释放槽位。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShareZipStreamService {

    private static final Duration READ_TIMEOUT = Duration.ofMinutes(10);

    private static final int CHUNK_SIZE = 64 * 1024;

    private static final int MAX_CONCURRENT_ZIPS = 3;

    /** 等待响应订阅的最长时间；超时后写线程自行退出并释放槽位。 */
    Duration subscribeTimeout = Duration.ofSeconds(10);

    /**
     * 专用平台线程池：ZIP 写入会在持有 ZipOutputStream 监视器时阻塞等待下游，
     * Halo 开启了虚拟线程，监视器内阻塞会钉住 Loom carrier 并拖垮全部请求；
     * 每个会话需要「拉取线程 + publishOn 写线程」两个平台线程。
     */
    private final ExecutorService zipWriteExecutor = Executors.newFixedThreadPool(
        MAX_CONCURRENT_ZIPS * 2, runnable -> {
            var thread = new Thread(runnable, "sharemanager-zip-writer");
            thread.setDaemon(true);
            return thread;
        });

    private final Scheduler zipWriteScheduler =
        Schedulers.fromExecutorService(zipWriteExecutor);

    private final Semaphore slots = new Semaphore(MAX_CONCURRENT_ZIPS);

    private final WebClient webClient = WebClient.builder()
        .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(256 * 1024))
        .build();

    /** ZIP 条目：展示路径 + 已解析下载目标。 */
    public record ResolvedItem(String path, DownloadTarget target) {
    }

    /** 并发 ZIP 槽位耗尽。 */
    public static class SlotUnavailableException extends IllegalStateException {

        public SlotUnavailableException(String message) {
            super(message);
        }
    }

    /**
     * 创建 ZIP 流。并发槽位在创建时同步获取、在写线程退出时释放；
     * 槽位耗尽时同步抛出 {@link IllegalStateException}，由调用方转为 429。
     */
    public Flux<DataBuffer> zipFlux(List<ResolvedItem> items) {
        if (!slots.tryAcquire()) {
            throw new SlotUnavailableException("打包任务繁忙");
        }
        var sink = Sinks.many().unicast()
            .<DataBuffer>onBackpressureBuffer(new ArrayBlockingQueue<>(16));
        var session = new ZipSession(items, sink);
        try {
            session.start();
        } catch (RuntimeException e) {
            slots.release();
            throw e;
        }
        return sink.asFlux()
            .doOnSubscribe(subscription -> session.onSubscribed())
            .doFinally(signal -> {
                if (signal == SignalType.CANCEL) {
                    session.abort();
                }
            });
    }

    private final class ZipSession {

        private final List<ResolvedItem> items;

        private final Sinks.Many<DataBuffer> sink;

        private final CountDownLatch subscribed = new CountDownLatch(1);

        private volatile Thread worker;

        private volatile boolean aborted;

        private ZipSession(List<ResolvedItem> items, Sinks.Many<DataBuffer> sink) {
            this.items = items;
            this.sink = sink;
        }

        private void start() {
            zipWriteScheduler.schedule(this::run);
        }

        private void run() {
            worker = Thread.currentThread();
            try {
                if (!awaitSubscription() || aborted) {
                    sink.tryEmitError(new IllegalStateException("响应未订阅，ZIP 打包取消"));
                    return;
                }
                writeZip();
            } finally {
                // blockLast 被中断时 Reactor 会重设中断位，避免污染线程池
                Thread.interrupted();
                slots.release();
            }
        }

        private boolean awaitSubscription() {
            try {
                return subscribed.await(subscribeTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return false;
            }
        }

        private void onSubscribed() {
            subscribed.countDown();
        }

        private void abort() {
            aborted = true;
            subscribed.countDown();
            var thread = worker;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
            }
        }

        private boolean isAborted() {
            return aborted;
        }

        private void writeZip() {
            try (var zip = new ZipOutputStream(
                new SinkOutputStream(sink, DefaultDataBufferFactory.sharedInstance, this::isAborted),
                StandardCharsets.UTF_8)) {
                var names = new HashSet<String>();
                for (var item : items) {
                    var entryName = FileNames.uniquePath(
                        item.path() == null || item.path().isBlank() ? "file" : item.path(),
                        names);
                    names.add(entryName);
                    zip.putNextEntry(new ZipEntry(entryName));
                    switch (item.target()) {
                        case DownloadTarget.LocalFile local ->
                            writeLocalEntry(zip, local.path());
                        case DownloadTarget.RemoteUri remote ->
                            writeRemoteEntry(zip, remote.uri());
                    }
                    zip.closeEntry();
                }
            } catch (Exception e) {
                // 不打印完整 URL（预签名 URL 的 query 含凭证）
                if (aborted) {
                    log.debug("ZIP 打包已中止: {}", redact(e));
                } else {
                    log.warn("ZIP 流式打包失败: {}", redact(e));
                }
                sink.tryEmitError(e);
                return;
            }
            sink.tryEmitComplete();
        }
    }

    @PreDestroy
    public void shutdown() {
        zipWriteScheduler.dispose();
        zipWriteExecutor.shutdownNow();
    }

    static String redact(Throwable e) {
        var message = e.getMessage() == null ? "" : e.getMessage();
        message = message.replaceAll("\\?[^\\s\"']+", "?<redacted>");
        return e.getClass().getSimpleName() + ": " + message;
    }

    private void writeLocalEntry(ZipOutputStream zip, Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            var buffer = new byte[CHUNK_SIZE];
            int read;
            while ((read = input.read(buffer)) != -1) {
                zip.write(buffer, 0, read);
            }
        }
    }

    private void writeRemoteEntry(ZipOutputStream zip, URI uri) {
        webClient.get().uri(uri).retrieve()
            .bodyToFlux(DataBuffer.class)
            .publishOn(zipWriteScheduler, 8)
            .map(ShareZipStreamService::readBytes)
            .doOnNext(bytes -> {
                try {
                    zip.write(bytes);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            })
            .blockLast(READ_TIMEOUT);
    }

    private static byte[] readBytes(DataBuffer buffer) {
        try {
            var bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            return bytes;
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    /**
     * 将 ZipOutputStream 的字节写入响应流；队列满时短暂等待，避免整包驻留内存。
     */
    private static final class SinkOutputStream extends OutputStream {

        private final Sinks.Many<DataBuffer> sink;

        private final DefaultDataBufferFactory factory;

        private final BooleanSupplier aborted;

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(CHUNK_SIZE);

        private SinkOutputStream(Sinks.Many<DataBuffer> sink,
                                 DefaultDataBufferFactory factory, BooleanSupplier aborted) {
            this.sink = sink;
            this.factory = factory;
            this.aborted = aborted;
        }

        @Override
        public void write(int b) {
            buffer.write(b);
            maybeEmit();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            buffer.write(bytes, offset, length);
            maybeEmit();
        }

        @Override
        public void flush() {
            emit();
        }

        @Override
        public void close() {
            emit();
        }

        private void maybeEmit() {
            if (buffer.size() >= CHUNK_SIZE) {
                emit();
            }
        }

        private void emit() {
            if (buffer.size() == 0) {
                return;
            }
            if (aborted.getAsBoolean()) {
                buffer.reset();
                throw new IllegalStateException("ZIP 打包已取消");
            }
            var dataBuffer = factory.wrap(buffer.toByteArray());
            buffer.reset();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            Sinks.EmitResult result;
            while ((result = sink.tryEmitNext(dataBuffer))
                == Sinks.EmitResult.FAIL_OVERFLOW) {
                if (aborted.getAsBoolean()) {
                    DataBufferUtils.release(dataBuffer);
                    throw new IllegalStateException("ZIP 打包已取消");
                }
                if (System.nanoTime() > deadline) {
                    DataBufferUtils.release(dataBuffer);
                    log.warn("ZIP 输出阻塞超时，可能客户端已断开");
                    throw new IllegalStateException("ZIP 输出阻塞超时");
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    DataBufferUtils.release(dataBuffer);
                    throw new IllegalStateException("ZIP 输出被中断", e);
                }
            }
            if (result.isFailure()) {
                DataBufferUtils.release(dataBuffer);
                throw new IllegalStateException("响应流已关闭");
            }
        }
    }
}
