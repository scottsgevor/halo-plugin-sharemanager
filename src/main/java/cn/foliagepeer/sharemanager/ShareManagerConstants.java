package cn.foliagepeer.sharemanager;

public final class ShareManagerConstants {

    public static final String PLUGIN_NAME = "sharemanager";

    public static final String CONSOLE_API_GROUP = "console.api.sharemanager.foliagepeer.cn";

    public static final String PUBLIC_API_GROUP = "api.sharemanager.foliagepeer.cn";

    public static final String VERSION = "v1alpha1";

    /** FileStat 扩展的分享归属 label。 */
    public static final String LABEL_SHARE = "sharemanager.foliagepeer.cn/share";

    /** Attachment 扩展的分享归属 label（语义与 FileStat 区分）。 */
    public static final String LABEL_SHARE_ATTACHMENT =
        "sharemanager.foliagepeer.cn/share-attachment";

    /** 用户主动保留的附件标记，孤儿扫描跳过带此 label 的附件。 */
    public static final String LABEL_SHARE_RETAINED = "sharemanager.foliagepeer.cn/retained";

    public static final String LABEL_FINGERPRINT_MIGRATED =
        "sharemanager.foliagepeer.cn/fingerprint-migrated";

    public static final String DEFAULT_SHARE_PREFIX = "share";

    private ShareManagerConstants() {
    }
}
