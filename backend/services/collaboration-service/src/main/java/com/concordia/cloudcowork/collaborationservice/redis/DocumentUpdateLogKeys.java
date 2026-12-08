package com.concordia.cloudcowork.collaborationservice.redis;

/** 正文日志的 key 统一在这里生成；调用者显式指定环境，避免本地测试与其他环境混用。 */
public final class DocumentUpdateLogKeys {
    private final String scope;

    public DocumentUpdateLogKeys(String scope) {
        if (scope == null || !scope.matches("[a-z][a-z0-9-]{0,31}")) {
            throw new IllegalArgumentException("Log scope must be a lowercase environment name");
        }
        this.scope = scope;
    }

    public String agentEditLease(long id) { return prefix(id) + ":edit:agent"; }
    public String humanEditLeases(long id) { return prefix(id) + ":edit:humans"; }
    public String updates(long documentId) { return prefix(documentId) + ":updates"; }
    public String head(long documentId) { return prefix(documentId) + ":head"; }
    public String dedup(long documentId) { return prefix(documentId) + ":dedup"; }
    public String archived(long documentId) { return prefix(documentId) + ":archived"; }
    public String generation(long documentId) { return prefix(documentId) + ":generation"; }
    public String wakeupTopic() { return "ccw:collab-log:v1:" + scope + ":wakeup"; }
    public String presenceMembers(long documentId) { return prefix(documentId) + ":presence:members"; }
    public String presenceExpires(long documentId) { return prefix(documentId) + ":presence:expires"; }
    public String recoveryEvidence(long documentId, String recoveryId, String suffix) {
        java.util.UUID.fromString(recoveryId);
        if (!java.util.Set.of("updates", "head", "dedup", "archived", "generation").contains(suffix))
            throw new IllegalArgumentException("Unknown recovery evidence key");
        return prefix(documentId) + ":recovery:" + recoveryId + ":" + suffix;
    }

    private String prefix(long documentId) {
        if (documentId <= 0) throw new IllegalArgumentException("Document ID must be positive");
        // 同一文档的 Stream、head、dedup 必须同 slot，后续 Lua 才能在 Redis Cluster 执行。
        // 不把所有文档都写进一个固定 hash tag，否则会集中到单个 slot。
        return "ccw:collab-log:v1:" + scope + ":{doc:" + documentId + "}";
    }
}
