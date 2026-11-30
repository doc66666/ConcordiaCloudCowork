package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import static com.concordia.cloudcowork.collaborationservice.DocumentContentClusterTest.JSON;
import static org.junit.jupiter.api.Assertions.*;

/** JSON-only eligibility tests. Does not construct the network/database fixture. */
class DocumentLoadEvidenceTest {
    private ObjectNode complete() {
        return (ObjectNode) JSON.readTree("""
                {"status":"PASSED","clients":2,"verifiedClientDocuments":2,
                 "documentChecks":[{"id":10,"updates":60}],"errors":{},
                 "notSent":0,"unacknowledged":0,"unexpectedCloses":0,
                 "sentUpdates":50,"receipts":50,
                 "totalSentIncludingWarmup":60,"totalAcceptedIncludingWarmup":60}
                """);
    }

    @Test void completeSuccessfulClientsAreEligibleForIndependentPgVerification() {
        assertTrue(DocumentClusterLoadTest.hasCompleteClientEvidence(complete()));
    }

    @Test void driverInvalidButFullyVerifiedClientsStillGetPgEvidenceWithoutChangingStatus() {
        var run = complete();
        run.put("status", "OVERLOADED_OR_INVALID");
        run.put("clientValidationStatus", "PASSED");
        assertTrue(DocumentClusterLoadTest.hasCompleteClientEvidence(run));
        assertEquals("OVERLOADED_OR_INVALID", run.path("status").asText());
    }

    @Test void incompleteOrFailedClientsAreNotEligible() {
        for (String field : new String[]{"verifiedClientDocuments", "errors", "notSent",
                "unacknowledged", "unexpectedCloses", "receipts", "totalAcceptedIncludingWarmup"}) {
            var run = complete();
            run.remove(field);
            assertFalse(DocumentClusterLoadTest.hasCompleteClientEvidence(run), field);
        }
        var run = complete();
        run.put("status", "FAILED");
        assertFalse(DocumentClusterLoadTest.hasCompleteClientEvidence(run));
        run.put("status", "OVERLOADED_OR_INVALID");
        assertFalse(DocumentClusterLoadTest.hasCompleteClientEvidence(run));
    }

    @Test void unexpectedClosesOrMissingReceiptsNeverBecomePgSuccessEligibility() {
        var run = complete();
        run.put("unexpectedCloses", 1);
        assertFalse(DocumentClusterLoadTest.hasCompleteClientEvidence(run));
        run.put("unexpectedCloses", 0);
        run.put("receipts", 49);
        assertFalse(DocumentClusterLoadTest.hasCompleteClientEvidence(run));
    }
}
