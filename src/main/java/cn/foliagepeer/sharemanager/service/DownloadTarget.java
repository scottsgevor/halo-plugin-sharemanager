package cn.foliagepeer.sharemanager.service;

import java.net.URI;
import java.nio.file.Path;
import org.springframework.http.MediaType;

/** 下载目标：本地文件走受控流式输出，对象存储走短时预签名跳转。 */
public sealed interface DownloadTarget {

    record LocalFile(Path path, String fileName, MediaType mediaType)
        implements DownloadTarget {
    }

    record RemoteUri(URI uri) implements DownloadTarget {
    }
}
