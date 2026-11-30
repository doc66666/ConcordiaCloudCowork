package com.concordia.cloudcowork.core.file.storage;

import java.util.UUID;

/** 存储地址从不接受前端路径/文件名，也不随文件树移动、重命名而变化。 */
public final class ObjectKeys {
    private ObjectKeys() {}
    public static String file(long workspaceId) {
        if (workspaceId <= 0) throw new IllegalArgumentException("workspaceId must be positive");
        return "files/" + workspaceId + "/" + UUID.randomUUID();
    }
}
