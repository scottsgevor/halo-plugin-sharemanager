package cn.foliagepeer.sharemanager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.foliagepeer.sharemanager.util.Ids;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

class GeneratorTest {

    @Test
    void randomIdFormat() {
        for (int i = 0; i < 50; i++) {
            var id = Ids.randomId(8);
            assertEquals(8, id.length());
            assertTrue(id.matches("[a-z2-9]{8}"));
        }
    }

    @Test
    void randomIdNotRepeating() {
        var ids = new HashSet<String>();
        for (int i = 0; i < 100; i++) {
            ids.add(Ids.randomId(8));
        }
        assertTrue(ids.size() > 95);
        assertNotEquals(Ids.randomId(8), Ids.randomId(8));
    }
}
