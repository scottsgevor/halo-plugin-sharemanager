package cn.foliagepeer.sharemanager.endpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import cn.foliagepeer.sharemanager.model.ShareLink;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import run.halo.app.extension.Metadata;

class ShareLinkVoMapperTest {

    private final ShareLinkVoMapper mapper = new ShareLinkVoMapper();

    @Test
    void toVoAggregatesTotalSizeAndSkipsNullSizes() {
        var link = link("share01", List.of(item("i1", 3L), item("i2", null), item("i3", 5L)));

        var vo = mapper.toVo(link, ShareLinkVoMapper.emptyStat(), null);

        assertEquals(8L, vo.totalSize());
        assertEquals(3, vo.itemCount());
    }

    @Test
    void toVoCountsItemsAndHandlesNullList() {
        var vo = mapper.toVo(link("share01", null), ShareLinkVoMapper.emptyStat(), null);

        assertEquals(0, vo.itemCount());
        assertEquals(0L, vo.totalSize());
    }

    @Test
    void toVoUsesProvidedPasswordWithoutDecrypting() {
        var vo = mapper.toVo(link("share01", List.of()), ShareLinkVoMapper.emptyStat(),
            "s3cret");

        assertEquals("s3cret", vo.password());
        assertNull(mapper.toVo(link("share01", List.of()), ShareLinkVoMapper.emptyStat(),
            null).password());
    }

    @Test
    void toDetailVoCarriesItemFields() {
        var uploaded = item("i1", 3L);
        uploaded.setPath("dir/a.txt");
        uploaded.setMediaType("text/plain");
        uploaded.setSourceType(ShareLink.SourceType.UPLOADED);
        uploaded.setAttachmentName("att-1");
        uploaded.setPolicyName("default-policy");
        var reference = item("i2", null);
        reference.setSourceType(null);
        var link = link("share01", List.of(uploaded, reference));

        var vo = mapper.toDetailVo(link, ShareLinkVoMapper.emptyStat(), null);

        assertEquals(2, vo.items().size());
        assertEquals("dir/a.txt", vo.items().get(0).path());
        assertEquals("text/plain", vo.items().get(0).mediaType());
        assertEquals("UPLOADED", vo.items().get(0).sourceType());
        assertEquals("att-1", vo.items().get(0).attachmentName());
        assertEquals("default-policy", vo.items().get(0).policyName());
        assertEquals("i2", vo.items().get(1).id());
        assertNull(vo.items().get(1).sourceType());
    }

    @Test
    void emptyStatZeroesCounters() {
        var stat = ShareLinkVoMapper.emptyStat();

        assertEquals(0L, stat.getSpec().getAccessCount());
        assertEquals(0L, stat.getSpec().getDownloadCount());
    }

    private static ShareLink link(String name, List<ShareLink.Item> items) {
        var link = new ShareLink();
        var metadata = new Metadata();
        metadata.setName(name);
        link.setMetadata(metadata);
        link.getSpec().setTitle("标题");
        link.getSpec().setSlug("demo");
        link.getSpec().setItems(items == null ? null : new ArrayList<>(items));
        return link;
    }

    private static ShareLink.Item item(String id, Long size) {
        var item = new ShareLink.Item();
        item.setId(id);
        item.setSize(size);
        return item;
    }
}
