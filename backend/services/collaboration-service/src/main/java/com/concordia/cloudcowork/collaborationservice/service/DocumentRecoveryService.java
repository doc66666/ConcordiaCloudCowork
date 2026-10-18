package com.concordia.cloudcowork.collaborationservice.service;

public interface DocumentRecoveryService {
    void request(long documentId, String reason);
    void assertReadable(long documentId);
    void runOnce(long documentId);
}
