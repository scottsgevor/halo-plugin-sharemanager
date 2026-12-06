package cn.foliagepeer.sharemanager.service;

import cn.foliagepeer.sharemanager.util.FileNames;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * 分享整包 ZIP 流式打包：不落临时文件，每次仅缓冲一个 64KB chunk。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShareZipStreamService {

    private static final Duration READ_TIMEOUT = Duration.ofMinutes(10);

    private static final int CHUNK_SIZE = 64 * 1024;

    private static final int MAX_CONCURRENT_ZIPS = 3;

    private final Semaphore slots = new Semaphore(MAX_CONCURRENT_ZIPS);

    private final WebClient webClient = WebClient.builder()
        .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(256 * 1024))
        .build();

    @Value("${server.port:8090}")
    private int serverPort;

    /** ZIP 条目：展示路径 + 已解析下载地址。 */
    public record ResolvedItem(String path, URI uri) {
    }

    /** 并发 ZIP 槽位耗尽。 */
    public static class SlotUnavailableException extends IllegalStateException {

        public SlotUnavailableException(String message) {
            super(message);
        }
    }

    /**
     * 创建 ZIP 流。并发槽位在创建时获取、在流结束/取消时释放；
     * 槽位耗尽时同步抛出 {@link IllegalStateException}，由调用方转为 429。
     */
    public Flux<DataBuffer> zipFlux(List<ResolvedItem> items) {
        if (!slots.tryAcquire()) {
            throw new SlotUnavailableException("打包任务繁忙");
        }
        var sink = Sinks.many().unicast()
            .<DataBuffer>onBackpressureBuffer(new ArrayBlockingQueue<>(16));
        Schedulers.boundedElastic().schedule(() -> writeZip(items, sink));
        return sink.asFlux().doFinally(signal -> slots.release());
    }

    private void writeZip(List<ResolvedItem> items, Sinks.Many<DataBuffer> sink) {
        try (var zip = new ZipOutputStream(
            new SinkOutputStream(sink, DefaultDataBufferFactory.sharedInstance),
            StandardCharsets.UTF_8)) {
            var names = new HashSet<String>();
            for (var item : items) {
                var entryName = FileNames.uniquePath(
                    item.path() == null || item.path().isBlank() ? "file" : item.path(),
                    names);
                names.add(entryName);
                var uri = absolute(item.uri());
                zip.putNextEntry(new ZipEntry(entryName));
                webClient.get().uri(uri).retrieve()
                    .bodyToFlux(DataBuffer.class)
                    .map(ShareZipStreamService::readBytes)
                    .doOnNext(bytes -> {
                        try {
                            zip.write(bytes);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .blockLast(READ_TIMEOUT);
                zip.closeEntry();
            }
        } catch (Exception e) {
            // 不打印完整 URL（预签名 URL 的 query 含凭证）
            log.warn("ZIP 流式打包失败: {}", redact(e));
            sink.tryEmitError(e);
            return;
        }
        sink.tryEmitComplete();
    }

    static String redact(Throwable e) {
        var message = e.getMessage() == null ? "" : e.getMessage();
        message = message.replaceAll("\\?[^\\s\"']+", "?<redacted>");
        return e.getClass().getSimpleName() + ": " + message;
    }

    private URI absolute(URI uri) {
        if (uri == null) {
            throw new IllegalStateException("无法解析下载地址");
        }
        if (uri.isAbsolute()) {
            return uri;
        }
        var path = uri.toString();
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        return URI.create("http://127.0.0.1:" + serverPort + "/" + path);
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

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(CHUNK_SIZE);

        private SinkOutputStream(Sinks.Many<DataBuffer> sink,
                                 DefaultDataBufferFactory factory) {
            this.sink = sink;
            this.factory = factory;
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
            var dataBuffer = factory.wrap(buffer.toByteArray());
            buffer.reset();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            Sinks.EmitResult result;
            while ((result = sink.tryEmitNext(dataBuffer))
                == Sinks.EmitResult.FAIL_OVERFLOW) {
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
