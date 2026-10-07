package com.concordia.cloudcowork.core.shared.model.enums;

public enum OutboxStatus {
    PENDING,
    PROCESSING,
    /** Broker acknowledged publication; does not mean every connection was closed. */
    PUBLISHED
}
