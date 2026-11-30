package com.concordia.cloudcowork.core.document;

import com.concordia.cloudcowork.core.document.exception.WsTicketUnavailableException;
import com.concordia.cloudcowork.core.document.service.impl.RealtimeRouteServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RealtimeRouteServiceTest {
    final DiscoveryClient discovery=mock(DiscoveryClient.class);
    @SuppressWarnings("unchecked")
    final ObjectProvider<DiscoveryClient> provider=mock(ObjectProvider.class);
    RealtimeRouteServiceImpl service(String mode) {
        when(provider.getIfAvailable()).thenReturn(discovery);
        return new RealtimeRouteServiceImpl(provider,mode,"ws://127.0.0.1:8082/realtime","collaboration-service");
    }
    ServiceInstance node(String url) {
        var node=mock(ServiceInstance.class);
        when(node.getMetadata()).thenReturn(Map.of("realtime-public-url",url,"realtime-enabled","true"));
        return node;
    }
    @Test void affinityIsStableAcrossCoreNodesAndDiscoveryOrderButExclusionFallsBack() {
        String a="wss://a.example/realtime",b="wss://b.example/realtime";
        var nodes=List.of(node(a),node(b));
        when(discovery.getInstances("collaboration-service")).thenReturn(nodes);
        var first=service("soft-affinity");String chosen=first.selectEndpoint(10,List.of());
        for(int i=0;i<20;i++) assertEquals(chosen,first.selectEndpoint(10,List.of()));
        when(discovery.getInstances("collaboration-service")).thenReturn(nodes.reversed());
        assertEquals(chosen,service("soft-affinity").selectEndpoint(10,List.of()));
        String alternate=first.selectEndpoint(10,List.of(chosen));
        assertNotEquals(chosen,alternate);
        var alternateNodes=List.of(node(alternate));
        when(discovery.getInstances("collaboration-service")).thenReturn(alternateNodes);
        assertEquals(alternate,first.selectEndpoint(10,List.of()));
        // 节点回来仅影响新票据，不需要移动已有连接。
        when(discovery.getInstances("collaboration-service")).thenReturn(nodes);
        assertEquals(chosen,first.selectEndpoint(10,List.of()));
    }
    @Test void invalidAndNonRealtimeInstancesAreNotReturnedAndExhaustionFailsClosed() {
        String good="wss://a.example/realtime";
        var management=mock(ServiceInstance.class);
        when(management.getMetadata()).thenReturn(Map.of("realtime-public-url","wss://unused.example/realtime","realtime-enabled","false"));
        var candidates=List.of(
                node("http://internal:8081"),node("wss://a.example/realtime?ticket=secret"),management,node(good));
        when(discovery.getInstances("collaboration-service")).thenReturn(candidates);
        var routes=service("soft-affinity");
        assertEquals(good,routes.selectEndpoint(10,null));
        assertThrows(WsTicketUnavailableException.class,()->routes.selectEndpoint(10,List.of(good)));
        when(discovery.getInstances("collaboration-service")).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(WsTicketUnavailableException.class,()->routes.selectEndpoint(10,List.of()));
    }
    @Test void fixedDoesNotRequireDiscoveryAndSpreadStaysInsideEligibleCandidates() {
        assertEquals("ws://127.0.0.1:8082/realtime",service("fixed").selectEndpoint(10,null));
        verifyNoInteractions(discovery);
        String a="wss://a.example/realtime",b="wss://b.example/realtime";
        var eligibleNodes=List.of(node(a),node(b));
        when(discovery.getInstances("collaboration-service")).thenReturn(eligibleNodes);
        var spread=service("spread");
        for(int i=0;i<20;i++) {
            assertTrue(List.of(a,b).contains(spread.selectEndpoint(10,null)));
            assertEquals(b,spread.selectEndpoint(10,List.of(a)));
        }
    }
}
