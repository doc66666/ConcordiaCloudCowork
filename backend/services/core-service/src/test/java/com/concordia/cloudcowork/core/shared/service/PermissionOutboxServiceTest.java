package com.concordia.cloudcowork.core.shared.service;

import com.concordia.cloudcowork.core.shared.mapper.PermissionOutboxMapper;
import com.concordia.cloudcowork.core.shared.model.entity.PermissionOutboxEvent;
import com.concordia.cloudcowork.core.shared.service.impl.PermissionOutboxServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PermissionOutboxServiceTest {
    @Test void returnsMapperListWithoutPerRowCallsOrCopying() {
        var mapper = mock(PermissionOutboxMapper.class);
        var result = List.of(new PermissionOutboxEvent(), new PermissionOutboxEvent());
        when(mapper.claimBatch(50, 30)).thenReturn(result);
        var service = new PermissionOutboxServiceImpl(mapper, 30);
        assertSame(result, service.claimBatch(50));
        verify(mapper).claimBatch(50, 30);
        verifyNoMoreInteractions(mapper);
    }

    @Test void emptyBatchStaysEmpty() {
        var mapper = mock(PermissionOutboxMapper.class);
        when(mapper.claimBatch(1, 60)).thenReturn(List.of());
        assertTrue(new PermissionOutboxServiceImpl(mapper, 60).claimBatch(1).isEmpty());
        verify(mapper).claimBatch(1, 60);
        verifyNoMoreInteractions(mapper);
    }

    @Test void rejectsInvalidBatchBeforeDatabaseAccess() {
        var mapper = mock(PermissionOutboxMapper.class);
        var service = new PermissionOutboxServiceImpl(mapper, 30);
        for (int size : new int[]{-1, 0, 101}) {
            assertThrows(IllegalArgumentException.class, () -> service.claimBatch(size));
        }
        verifyNoInteractions(mapper);
    }

    @Test void rejectsNonPositiveLease() {
        var mapper = mock(PermissionOutboxMapper.class);
        assertThrows(IllegalArgumentException.class, () -> new PermissionOutboxServiceImpl(mapper, 0));
        assertThrows(IllegalArgumentException.class, () -> new PermissionOutboxServiceImpl(mapper, -1));
    }

    @Test void doesNotHideDatabaseFailureAsAnEmptyBatch() {
        var mapper = mock(PermissionOutboxMapper.class);
        var failure = new DataAccessResourceFailureException("Database unavailable");
        when(mapper.claimBatch(50, 30)).thenThrow(failure);
        var service = new PermissionOutboxServiceImpl(mapper, 30);
        assertSame(failure, assertThrows(DataAccessResourceFailureException.class, () -> service.claimBatch(50)));
    }
}
