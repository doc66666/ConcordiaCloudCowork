package com.concordia.cloudcowork.core.document.model.value;

public final class RedisPrefix {
    private RedisPrefix() {
    }

    public static String workspaceTreeLock(Long workspaceId) {
        return "ccw:workspace:" + workspaceId + ":tree:lock";
    }
}
