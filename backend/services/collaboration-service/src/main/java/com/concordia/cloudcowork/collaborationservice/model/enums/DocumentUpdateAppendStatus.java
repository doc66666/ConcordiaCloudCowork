package com.concordia.cloudcowork.collaborationservice.model.enums;

/** 只表示 Redis 日志追加结果，不表示已完成耐久确认或 PostgreSQL 归档。 */
public enum DocumentUpdateAppendStatus {
    APPENDED,
    DUPLICATE
}
