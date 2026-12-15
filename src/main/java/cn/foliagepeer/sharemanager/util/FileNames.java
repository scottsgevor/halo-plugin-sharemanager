package cn.foliagepeer.sharemanager.util;

import java.util.Set;

public final class FileNames {

    private FileNames() {
    }

    /**
     * 取最后一个路径段的安全扩展名（含点，仅字母数字 1-16 位），无扩展名返回空串。
     */
    public static String extensionWithDot(String rawName) {
        if (rawName == null) {
            return "";
        }
        var normalized = rawName.replace('\\', '/');
        var slash = normalized.lastIndexOf('/');
        var name = slash >= 0 ? normalized.substring(slash + 1) : normalized;
        var dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        var ext = name.substring(dot + 1);
        return ext.matches("[A-Za-z0-9]{1,16}") ? "." + ext : "";
    }

    /**
     * 非法/空路径的回退随机路径：保留首个可用的原扩展名，满足存储策略的扩展名与 MIME 校验。
     */
    public static String randomPathWithExtension(String... candidates) {
        if (candidates != null) {
            for (var candidate : candidates) {
                var ext = extensionWithDot(candidate);
                if (!ext.isEmpty()) {
                    return Ids.randomId(12) + ext;
                }
            }
        }
        return Ids.randomId(12);
    }

    /**
     * 若路径已存在，则追加随机后缀生成 "name-xxxxxxxx.ext"，对齐 Halo 官方附件命名习惯。
     */
    public static String uniquePath(String path, Set<String> existing) {
        if (!existing.contains(path)) {
            return path;
        }
        var slash = path.lastIndexOf('/');
        var dir = slash >= 0 ? path.substring(0, slash + 1) : "";
        var fileName = slash >= 0 ? path.substring(slash + 1) : path;
        var dot = fileName.lastIndexOf('.');
        var base = dot > 0 ? fileName.substring(0, dot) : fileName;
        var ext = dot > 0 ? fileName.substring(dot) : "";
        while (true) {
            var candidate = dir + base + "-" + Ids.randomId(8) + ext;
            if (!existing.contains(candidate)) {
                return candidate;
            }
        }
    }
}
