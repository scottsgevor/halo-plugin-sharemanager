package cn.foliagepeer.sharemanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.foliagepeer.sharemanager.util.FileNames;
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
        var pattern = "[a-z2-9]{8}";
        var renamed = FileNames.uniquePath("a.txt", Set.of("a.txt"));
        assertNotEquals("a.txt", renamed);
        assertTrue(renamed.matches("a-" + pattern + "\\.txt"), renamed);

        var dirRenamed = FileNames.uniquePath("dir/b.md", Set.of("dir/b.md"));
        assertTrue(dirRenamed.matches("dir/b-" + pattern + "\\.md"), dirRenamed);

        var noExt = FileNames.uniquePath("no-ext", Set.of("no-ext"));
        assertTrue(noExt.matches("no-ext-" + pattern), noExt);

        assertEquals("keep.txt", FileNames.uniquePath("keep.txt", Set.of("other.txt")));
    }

    @Test
    void mediaTypes() {
        assertEquals("image/png", ShareFileStorage.mediaTypeFor("a.png"));
        assertEquals("application/pdf", ShareFileStorage.mediaTypeFor("b.PDF"));
        assertEquals("application/octet-stream", ShareFileStorage.mediaTypeFor("x.unknown"));
        assertEquals("application/octet-stream", ShareFileStorage.mediaTypeFor(null));
    }

    @Test
    void randomPathPreservesSafeExtension() {
        var png = FileNames.randomPathWithExtension("a.png");
        assertTrue(png.matches("[a-z2-9]{12}\\.png"), png);

        var upper = FileNames.randomPathWithExtension("../x.PNG");
        assertTrue(upper.matches("[a-z2-9]{12}\\.PNG"), upper);

        var backslash = FileNames.randomPathWithExtension("C:\\dir\\report.pdf");
        assertTrue(backslash.matches("[a-z2-9]{12}\\.pdf"), backslash);

        var fromSecond = FileNames.randomPathWithExtension("noext", "../dir/photo.jpg");
        assertTrue(fromSecond.matches("[a-z2-9]{12}\\.jpg"), fromSecond);
    }

    @Test
    void randomPathFallsBackWithoutInvalidExtension() {
        assertTrue(FileNames.randomPathWithExtension("noext", ".bashrc", "a.",
            "a.toolongextension123", "a.p!ng").matches("[a-z2-9]{12}"));
        assertTrue(FileNames.randomPathWithExtension().matches("[a-z2-9]{12}"));
        assertTrue(FileNames.randomPathWithExtension((String[]) null)
            .matches("[a-z2-9]{12}"));
    }
}
