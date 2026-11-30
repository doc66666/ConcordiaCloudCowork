package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.service.impl.ConnectionRegistryServiceImpl;
import io.netty.channel.Channel;
import io.netty.channel.DefaultChannelId;
import org.junit.jupiter.api.Test;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConnectionRegistryTest {
    @Test void duplicateRegistrationAndSingleDisconnectKeepOtherTabsAndCopiesIndependent() {
        var registry = new ConnectionRegistryServiceImpl();
        var first = channel(); var second = channel();
        registry.register(42, 8, first); registry.register(42, 8, first); registry.register(42, 8, second);
        assertEquals(2, registry.findConnections(42, 8).size());
        registry.findConnections(42, 8).clear();
        assertEquals(2, registry.findConnections(42, 8).size());
        registry.unregisterConnection(42, 8, first); registry.unregisterConnection(42, 8, first);
        assertEquals(second, registry.findConnections(42, 8).getFirst());
        registry.unregisterConnection(42, 8, second);
        assertTrue(registry.findConnections(42, 8).isEmpty());
    }

    @Test void concurrentLastDisconnectAndNewRegistrationDoNotLoseNewConnection() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < 100; i++) {
                var registry = new ConnectionRegistryServiceImpl();
                var first = channel(); var second = channel();
                registry.register(42, 8, first);
                var start = new CountDownLatch(1);
                var remove = pool.submit(() -> { start.await(); registry.unregisterConnection(42, 8, first); return null; });
                var add = pool.submit(() -> { start.await(); registry.register(42, 8, second); return null; });
                start.countDown(); remove.get(3, TimeUnit.SECONDS); add.get(3, TimeUnit.SECONDS);
                assertEquals(second, registry.findConnections(42, 8).getFirst());
            }
        }
    }

    @Test void watermarksAreMonotonicScopedAndRemainAfterLastDisconnect() throws Exception {
        var registry = new ConnectionRegistryServiceImpl();
        assertEquals(0, registry.getChangeVersion(42, 8));
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new java.util.ArrayList<Future<?>>();
            for (int i = 1; i <= 100; i++) {
                int version = i;
                tasks.add(pool.submit(() -> registry.recordChangeVersion(42, 8, version)));
            }
            for (var task : tasks) task.get(3, TimeUnit.SECONDS);
        }
        assertEquals(100, registry.recordChangeVersion(42, 8, 3));
        assertEquals(0, registry.getChangeVersion(42, 9));
        assertEquals(0, registry.getChangeVersion(43, 8));
        var connection = channel(); registry.register(42, 8, connection);
        registry.unregisterConnection(42, 8, connection);
        assertEquals(100, registry.getChangeVersion(42, 8));
        assertThrows(IllegalArgumentException.class, () -> registry.recordChangeVersion(42, 8, 0));
    }

    @Test void inactiveConnectionIsNotRegistered() {
        var registry = new ConnectionRegistryServiceImpl();
        registry.register(42, 8, mock(Channel.class));
        assertTrue(registry.findConnections(42, 8).isEmpty());
    }

    static Channel channel() {
        var channel = mock(Channel.class);
        when(channel.id()).thenReturn(DefaultChannelId.newInstance());
        when(channel.isActive()).thenReturn(true);
        when(channel.attr(com.concordia.cloudcowork.collaborationservice.handler.WsTicketHandshakeHandler.IDENTITY))
                .thenReturn(new io.netty.util.DefaultAttributeMap().attr(com.concordia.cloudcowork.collaborationservice.handler.WsTicketHandshakeHandler.IDENTITY));
        return channel;
    }
}
