package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.foliagepeer.sharemanager.util.FileNames;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ShareFileStorageTest {

    @Test
    void sanitizeValidPaths() {
        assertEquals("a/b.txt", ShareFileStorage.sanitizeRelPath("a/b.txt"));
        assertEquals("a/b.txt", ShareFileStorage.sanitizeRelPath("/a//./b.txt"));
        assertEquals("a/b.txt", ShareFileStorage.sanitizeRelPath("a\\b.txt"));
        assertEquals("中文 文件.pdf", ShareFileStorage.sanitizeRelPath("中文 文件.pdf"));
    }

    @Test
    void sanitizeInvalidPaths() {
        assertNull(ShareFileStorage.sanitizeRelPath(null));
        assertNull(ShareFileStorage.sanitizeRelPath(""));
        assertNull(ShareFileStorage.sanitizeRelPath("./"));
        assertNull(ShareFileStorage.sanitizeRelPath("../etc/passwd"));
        assertNull(ShareFileStorage.sanitizeRelPath("a/../../b"));
        assertNull(ShareFileStorage.sanitizeRelPath("a/.."));
    }

    @Test
    void uniquePathRenames() {
        Set<String> existing = new HashSet<>();
        existing.add("a.txt");
        assertEquals("a (1).txt", FileNames.uniquePath("a.txt", existing));
        existing.add("a (1).txt");
        assertEquals("a (2).txt", FileNames.uniquePath("a.txt", existing));
        existing.add("dir/b.md");
        assertEquals("dir/b (1).md", FileNames.uniquePath("dir/b.md", existing));
        assertEquals("no-ext (1)",
            FileNames.uniquePath("no-ext", Set.of("no-ext")));
    }

    @Test
    void mediaTypes() {
        assertEquals("image/png", ShareFileStorage.mediaTypeFor("a.png"));
        assertEquals("application/pdf", ShareFileStorage.mediaTypeFor("b.PDF"));
        assertEquals("application/octet-stream", ShareFileStorage.mediaTypeFor("x.unknown"));
        assertEquals("application/octet-stream", ShareFileStorage.mediaTypeFor(null));
    }
}
