package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.client.YjsCodecClient;
import com.concordia.cloudcowork.collaborationservice.exception.RealtimeRequestException;
import com.concordia.cloudcowork.collaborationservice.model.enums.RealtimeErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class YjsCodecClientTest {
    @Test void doesNotRedirectOrRetryAndPreservesInvalidContentClassification() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var status=new AtomicInteger(200);var calls=new AtomicInteger();var redirected=new AtomicInteger();
        server.createContext("/validate",e->{
            calls.incrementAndGet();assertEquals("test-token",e.getRequestHeaders().getFirst("X-Codec-Token"));
            assertTrue(new String(e.getRequestBody().readAllBytes()).contains("AAA="));
            e.getResponseHeaders().set("Location","/elsewhere");e.sendResponseHeaders(status.get(),2);
            try(var out=e.getResponseBody()){out.write("{}".getBytes());}
        });
        server.createContext("/elsewhere",e->{redirected.incrementAndGet();e.sendResponseHeaders(200,-1);e.close();});
        server.start();
        try(var client=new YjsCodecClient("http://127.0.0.1:"+server.getAddress().getPort(),"test-token")) {
            client.validate(new byte[]{0,0});
            status.set(302);assertEquals(RealtimeErrorCode.PERSISTENCE_UNAVAILABLE,
                    assertThrows(RealtimeRequestException.class,()->client.validate(new byte[]{0,0})).getCode());
            status.set(503);assertThrows(RealtimeRequestException.class,()->client.validate(new byte[]{0,0}));
            status.set(400);assertEquals(RealtimeErrorCode.INVALID_BINARY_HEADER,
                    assertThrows(RealtimeRequestException.class,()->client.validate(new byte[]{0,0})).getCode());
            assertEquals(4,calls.get());assertEquals(0,redirected.get());
        } finally {server.stop(0);}
    }
}
