package cn.foliagepeer.sharemanager.util;

import java.util.Set;

public final class FileNames {

    private FileNames() {
    }

    /**
     * 若路径已存在，则生成为 "name (1).ext"、"name (2).ext" 形式。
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
        for (int i = 1; ; i++) {
            var candidate = dir + base + " (" + i + ")" + ext;
            if (!existing.contains(candidate)) {
                return candidate;
            }
        }
    }
}
