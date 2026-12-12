package cn.foliagepeer.sharemanager.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 批量上传在途保护：阻止孤儿扫描删除尚未写入分享条目的附件。
 *
 * <p>仅进程内有效；多副本共享数据目录时，其他副本的扫描仍可能删除在途附件
 * （与 README 的单实例假设一致）。
 */
@Component
public class UploadBatchGuard {

    private final Map<String, Integer> active = new ConcurrentHashMap<>();

    public void begin(String shareName) {
        if (StringUtils.hasText(shareName)) {
            active.merge(shareName, 1, Integer::sum);
        }
    }

    public void end(String shareName) {
        if (StringUtils.hasText(shareName)) {
            active.computeIfPresent(shareName,
                (key, count) -> count <= 1 ? null : count - 1);
        }
    }

    public boolean isActive(String shareName) {
        return StringUtils.hasText(shareName)
            && active.getOrDefault(shareName, 0) > 0;
    }
}
