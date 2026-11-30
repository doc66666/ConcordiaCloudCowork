package com.concordia.cloudcowork.core.workspace.model.enums;

/** Membership lifecycle stored in core.workspace_member.status. */
public enum WorkspaceMemberStatus {
    /** Current member; may access the workspace according to role. */
    ACTIVE,
    /** Membership is retained, but workspace access is temporarily denied. */
    SUSPENDED,
    /** Former member; history is retained and workspace access is denied. */
    LEFT
}
