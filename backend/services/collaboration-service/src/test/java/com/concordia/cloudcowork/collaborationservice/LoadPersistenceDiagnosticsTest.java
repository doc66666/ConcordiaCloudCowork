package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.*;
import java.sql.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoadPersistenceDiagnosticsTest {
    @TempDir Path directory;
    private final JsonMapper json = JsonMapper.builder().build();

    @Test void failedLoadStillReadsPostgresWithoutClaimingTextOrCapacityPass() throws Exception {
        Files.writeString(directory.resolve("report.json"), """
            {"cases":[{"name":"hot","status":"OVERLOADED_OR_INVALID","receipts":12,
              "documentChecks":[{"id":10,"updates":12}]}]}
            """);
        var connection = mock(Connection.class); var statement = mock(PreparedStatement.class); var rows = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows); when(rows.next()).thenReturn(true, false);
        when(rows.getLong("snapshot_seq")).thenReturn(5L); when(rows.getLong("archived_seq")).thenReturn(10L);
        when(rows.getLong("stored_count")).thenReturn(9L); when(rows.getLong("through_archived")).thenReturn(9L);
        when(rows.getString("recovery_id")).thenReturn("0");
        LoadPersistenceDiagnostics.capture(directory,"it-fixture",List.of(10L),()->connection,10,true);
        var result=json.readTree(Files.readString(directory.resolve("persistence-diagnostics.json")));
        assertEquals("OBSERVED",result.path("status").asText());
        assertEquals("OVERLOADED_OR_INVALID",result.path("loadCases").get(0).path("loadStatus").asText());
        var document=result.path("documents").get(0);
        assertEquals(1,document.path("missingThroughArchived").asLong());
        assertEquals("MISMATCH",document.path("clientCountComparison").asText());
        verify(connection).setReadOnly(true); verify(connection).close();
        verify(statement).setQueryTimeout(1); verify(statement).setString(1,"it-fixture");
        verify(statement).setLong(2,10); verify(statement,never()).executeUpdate();
    }
    @Test void connectionFailureLeavesEvidenceRatherThanEmptyList() throws Exception {
        LoadPersistenceDiagnostics.capture(directory,"it-fixture",List.of(10L),
                ()->{throw new SQLException("not logged password", "08001");},10,true);
        String text=Files.readString(directory.resolve("persistence-diagnostics.json"));
        assertEquals("UNAVAILABLE",json.readTree(text).path("status").asText());
        assertEquals("08001",json.readTree(text).path("sqlState").asText());
        assertFalse(text.contains("password"));
    }
    @Test void missingAndMalformedReportsDoNotBecomeZeroExpectedUpdates() throws Exception {
        assertEquals("UNKNOWN",LoadPersistenceDiagnostics.assess(1,3,3,3,null).get("clientCountComparison"));
        Files.writeString(directory.resolve("report.json"),"{broken");
        LoadPersistenceDiagnostics.capture(directory,"it-fixture",List.of(10L),null,10,true);
        var result=json.readTree(Files.readString(directory.resolve("persistence-diagnostics.json")));
        assertEquals("UNKNOWN",result.path("receiptEvidence").asText());
        assertEquals("SKIPPED",result.path("status").asText());
    }
    @Test void zeroBudgetDoesNotOpenConnection() throws Exception {
        LoadPersistenceDiagnostics.capture(directory,"it-fixture",List.of(10L),
                ()->{fail("Must not connect");return null;},0,false);
        var result=json.readTree(Files.readString(directory.resolve("persistence-diagnostics.json")));
        assertEquals("DISABLED",result.path("reason").asText()); assertFalse(result.path("loadCoordinatorStopped").asBoolean());
    }
    @Test void queryFailureStopsWithoutRetryAndClosesConnection() throws Exception {
        var connection=mock(Connection.class);var statement=mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenThrow(new SQLException("timeout","57014"));
        LoadPersistenceDiagnostics.capture(directory,"it-fixture",List.of(10L,11L),()->connection,10,true);
        var result=json.readTree(Files.readString(directory.resolve("persistence-diagnostics.json")));
        assertEquals("UNAVAILABLE",result.path("status").asText());
        assertEquals(1,result.path("documents").size());verify(statement,times(1)).executeQuery();verify(connection).close();
    }
    @Test void interruptionLeavesMarkerWithoutTryingToConnectOrClearingInterrupt() throws Exception {
        Thread.currentThread().interrupt();
        try {
            LoadPersistenceDiagnostics.capture(directory,"it-fixture",List.of(10L),
                    ()->{fail("Interrupted diagnostics must not connect");return null;},10,false);
            assertTrue(Thread.currentThread().isInterrupted());
            var result=json.readTree(Files.readString(directory.resolve("persistence-diagnostics.json")));
            assertEquals("SKIPPED",result.path("status").asText());assertEquals("INTERRUPTED",result.path("reason").asText());
        } finally { Thread.interrupted(); }
    }
    @Test void snapshotBehindIsNotMissingDurableDataButArchivedHolesAre() {
        var normal=LoadPersistenceDiagnostics.assess(5,10,10,10,10L);
        assertEquals("STRUCTURALLY_CONSISTENT",normal.get("status"));assertEquals(5L,normal.get("snapshotLag"));
        assertEquals("STRUCTURAL_MISMATCH",LoadPersistenceDiagnostics.assess(5,10,10,9,10L).get("status"));
        assertEquals("STRUCTURAL_MISMATCH",LoadPersistenceDiagnostics.assess(11,10,10,10,10L).get("status"));
    }
}
