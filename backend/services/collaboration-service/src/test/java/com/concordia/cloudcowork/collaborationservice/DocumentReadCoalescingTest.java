package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.model.dto.DocumentWatermarksDto;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.redis.DocumentUpdateLogKeys;
import com.concordia.cloudcowork.collaborationservice.service.*;
import com.concordia.cloudcowork.collaborationservice.service.impl.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.EventExecutorGroup;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentReadCoalescingTest {
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    @Test @SuppressWarnings("unchecked")
    void oneAtomicReadAndMissingOrInvalidStateNeverLooksHealthy() {
        var redis=(RedisTemplate<String,byte[]>)mock(RedisTemplate.class);
        var values=(ValueOperations<String,byte[]>)mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var keys=new DocumentUpdateLogKeys("it-watermarks");
        var log=new DocumentUpdateLogServiceImpl(redis,new DefaultRedisScript<>(),keys);
        var expected=List.of(keys.generation(10),keys.head(10),keys.archived(10));
        when(values.multiGet(expected)).thenReturn(List.of(bytes("g"),bytes("5"),bytes("3")));
        var marks=log.watermarks(10);
        assertEquals("g",marks.getGeneration()); assertEquals(5,marks.getHead()); assertEquals(3,marks.getArchived());
        verify(values).multiGet(expected); verifyNoMoreInteractions(values);
        when(values.multiGet(expected)).thenReturn(Arrays.asList(bytes("g"),null,bytes("3")));
        assertEquals(RealtimeErrorCode.RESYNC_REQUIRED,assertThrows(RealtimeRequestException.class,()->log.watermarks(10)).getCode());
        when(values.multiGet(expected)).thenReturn(Arrays.asList(bytes("DELETED"),null,null));
        assertEquals(RealtimeErrorCode.DOCUMENT_NOT_ACCESSIBLE,assertThrows(RealtimeRequestException.class,()->log.watermarks(10)).getCode());
        when(values.multiGet(expected)).thenReturn(List.of(bytes("g"),bytes("2"),bytes("3")));
        assertThrows(RealtimeRequestException.class,()->log.watermarks(10));
    }

    @Test void idleRoomSkipsLogReadsButNewJoinAndDurableAdvanceStillGetProgress() {
        var content=mock(DocumentContentService.class);
        when(content.watermarks(10)).thenReturn(new DocumentWatermarksDto("g",5,3));
        var sync=mock(DocumentUpdateSyncService.class);
        var pump=new DocumentRealtimeServiceImpl(content,sync,Runnable::run,Runnable::run,100);
        ReflectionTestUtils.setField(pump,"progressHeartbeatMs",5000L);
        var handler=spy(new RealtimeTextHandler(mock(DocumentSessionService.class),new RealtimeMessageCodec(),
                mock(EventExecutorGroup.class),mock(ConnectionRegistryService.class),30));
        doNothing().when(handler).contentProgress(any(),anyLong(),anyLong(),anyString());
        var channel=new EmbeddedChannel(handler);
        try {
            pump.register(10,5,"g",channel);
            ReflectionTestUtils.invokeMethod(pump,"tick"); channel.runPendingTasks();
            ReflectionTestUtils.invokeMethod(pump,"tick"); channel.runPendingTasks();
            verify(handler,times(1)).contentProgress(any(),eq(5L),eq(3L),eq("g"));
            verifyNoInteractions(sync);
            when(content.watermarks(10)).thenReturn(new DocumentWatermarksDto("g",5,5));
            ReflectionTestUtils.invokeMethod(pump,"tick"); channel.runPendingTasks();
            verify(handler).contentProgress(any(),eq(5L),eq(5L),eq("g"));
            // A fresh registration must not wait for an unchanged watermark's heartbeat.
            pump.register(10,5,"g",channel);
            ReflectionTestUtils.invokeMethod(pump,"tick"); channel.runPendingTasks();
            verify(handler,times(2)).contentProgress(any(),eq(5L),eq(5L),eq("g"));
            var rooms=(Map<?,?>)ReflectionTestUtils.getField(pump,"rooms");
            ReflectionTestUtils.setField(rooms.get(10L),"progressAt",0L);
            ReflectionTestUtils.invokeMethod(pump,"tick"); channel.runPendingTasks();
            verify(handler,times(3)).contentProgress(any(),eq(5L),eq(5L),eq("g"));
        } finally { ReflectionTestUtils.invokeMethod(pump,"stop");channel.finishAndReleaseAll(); }
    }

    @Test @SuppressWarnings("unchecked")
    void notificationsCoalesceAndHaveAFiniteDocumentBudget() {
        var redis=(RedisTemplate<String,byte[]>)mock(RedisTemplate.class);
        var events=mock(ApplicationEventPublisher.class);
        var notifier=new DocumentUpdateNotifier(redis,mock(LettuceConnectionFactory.class),
                new DocumentUpdateLogKeys("it-notify"),events);
        try {
            for(int i=0;i<1000;i++) notifier.appended(10);
            ReflectionTestUtils.invokeMethod(notifier,"flush");
            verify(events,times(1)).publishEvent(new DocumentUpdateAvailable(10));
            verify(redis,timeout(2000).times(1)).convertAndSend(anyString(),any());
            for(int i=1;i<=2000;i++) notifier.appended(i);
            var pending=(Map<?,?>)ReflectionTestUtils.getField(notifier,"pending");
            assertEquals(1024,pending.size());
            ReflectionTestUtils.invokeMethod(notifier,"flush");
            assertEquals(960,pending.size());
        } finally { notifier.close(); }
    }
}
