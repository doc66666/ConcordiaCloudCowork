package com.concordia.cloudcowork.core.shared.config;

import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.apache.rocketmq.client.apis.producer.ProducerBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RocketMqConfigTest {
    @Test void disabledByDefaultDoesNotConnectToMq() {
        new ApplicationContextRunner().withUserConfiguration(RocketMqConfig.class).run(context -> {
            assertNull(context.getStartupFailure());
            assertTrue(context.getBeansOfType(Producer.class).isEmpty());
            assertTrue(context.getBeansOfType(ClientServiceProvider.class).isEmpty());
        });
    }

    @Test void createsReusableProducerWithExplicitTopicAndRetryBound() throws Exception {
        var provider = mock(ClientServiceProvider.class);
        var builder = mock(ProducerBuilder.class, RETURNS_SELF);
        var producer = mock(Producer.class);
        var configuration = ClientConfiguration.newBuilder().setEndpoints("127.0.0.1:18081").enableSsl(false).build();
        when(provider.newProducerBuilder()).thenReturn(builder);
        when(builder.build()).thenReturn(producer);
        assertSame(producer, new RocketMqConfig().permissionEventProducer(provider, configuration, "permission-events"));
        verify(builder).setClientConfiguration(configuration);
        verify(builder).setTopics("permission-events");
        verify(builder).setMaxAttempts(3);
        verify(builder).build();
    }
}
