package com.concordia.cloudcowork.core.shared.cache;

import java.util.Locale;
import java.util.Base64;
import java.nio.charset.StandardCharsets;

/** 只在这里拼接查询缓存 key；与限流、票据、分布式锁的命名空间隔离。 */
public final class LookupCacheKeys {
    private LookupCacheKeys() { }

    public static String user(long userId) { return key("user:" + userId); }
    public static String userEmail(String email) {
        // 编码防止邮箱里的特殊字符干扰 Cluster hash tag；编码不是加密。
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        return key("user-email:" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(normalized.getBytes(StandardCharsets.UTF_8)));
    }
    public static String workspace(long workspaceId) { return key("workspace:" + workspaceId); }
    public static String member(long workspaceId, long userId) {
        return key("member:" + workspaceId + ":" + userId);
    }
    public static String document(long nodeId) { return key("document:" + nodeId); }
    public static String revision(String dataKey) { return dataKey + ":revision"; }
    /** 固定算法版本；bitmap、generation、ready 必须同一个 Cluster slot。 */
    public static String bloomPrefix() { return "ccw:lookup:bloom:v1:{lookup-directory}"; }

    private static String key(String identity) {
        // 数据与 revision 使用相同 Redis Cluster hash tag，Lua 不跨 slot。
        return "ccw:lookup:v1:{" + identity + "}:data";
    }
}
