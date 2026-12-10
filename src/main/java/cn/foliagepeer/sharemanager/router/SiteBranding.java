package cn.foliagepeer.sharemanager.router;

/**
 * 分享页展示用的站点品牌信息。字段为 null 表示未配置，模板据此决定是否渲染。
 */
public record SiteBranding(String title, String subtitle, String logo, String favicon) {

    public static SiteBranding empty() {
        return new SiteBranding(null, null, null, null);
    }

    public boolean hasTitle() {
        return title != null;
    }

    public boolean hasLogo() {
        return logo != null;
    }

    public boolean hasFavicon() {
        return favicon != null;
    }
}
