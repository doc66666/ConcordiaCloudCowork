package com.concordia.cloudcowork.collaborationservice.model.enums;

/** PENDING 有限检查；REBUILDING 已隔离旧日志；其余均为停止自动重试的终态。 */
public enum DocumentRecoveryStatus {
    PENDING, REBUILDING, RESOLVED, DEGRADED, FAILED, CANCELLED;
    public boolean terminal() { return this != PENDING && this != REBUILDING; }
    public boolean requiresNotification() { return this == DEGRADED || this == FAILED; }
}
