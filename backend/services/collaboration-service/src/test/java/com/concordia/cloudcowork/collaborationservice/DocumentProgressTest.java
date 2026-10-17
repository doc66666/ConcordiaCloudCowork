package com.concordia.cloudcowork.collaborationservice;

import com.concordia.cloudcowork.collaborationservice.handler.RealtimeTextHandler;
import com.concordia.cloudcowork.collaborationservice.protocol.RealtimeMessageCodec;
import com.concordia.cloudcowork.collaborationservice.service.*;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.concurrent.EventExecutorGroup;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DocumentProgressTest {
    @Test void headSampleTakenBeforeDeliveryCannotReportFalseRollback() {
        var handler=new RealtimeTextHandler(mock(DocumentSessionService.class),new RealtimeMessageCodec(),
                mock(EventExecutorGroup.class),mock(ConnectionRegistryService.class),30)
                .withContentService(mock(DocumentRealtimeService.class));
        var channel=new EmbeddedChannel(handler);
        try {
            ReflectionTestUtils.setField(handler,"contentInitialized",true);
            ReflectionTestUtils.setField(handler,"contentGeneration","generation");
            ReflectionTestUtils.setField(handler,"lastSent",2L);
            ReflectionTestUtils.setField(handler,"lastApplied",2L);
            handler.contentProgress(channel.pipeline().context(handler),1,0,"generation");
            TextWebSocketFrame frame=channel.readOutbound();
            try { assertEquals("2",JsonMapper.builder().build().readTree(frame.text()).path("data").path("head").asText()); }
            finally { frame.release(); }
        } finally { channel.finishAndReleaseAll(); }
    }
}
