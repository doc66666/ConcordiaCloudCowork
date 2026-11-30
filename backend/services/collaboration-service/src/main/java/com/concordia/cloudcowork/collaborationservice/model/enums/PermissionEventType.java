package com.concordia.cloudcowork.collaborationservice.model.enums;

/** 与 core 的权限事件消息协议保持一致。 */
public enum PermissionEventType {
    WORKSPACE_MEMBER_REMOVED,
    WORKSPACE_MEMBER_ROLE_CHANGED,
    DOCUMENT_DELETED,
    WORKSPACE_ARCHIVED,
    LOGIN_SESSION_REVOKED
}
