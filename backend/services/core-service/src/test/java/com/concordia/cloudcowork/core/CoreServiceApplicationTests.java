package com.concordia.cloudcowork.core;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CoreServiceApplicationTests {

    @Test
    void exposesApplicationEntryPoint() {
        assertThat(CoreServiceApplication.class).isNotNull();
    }

}
